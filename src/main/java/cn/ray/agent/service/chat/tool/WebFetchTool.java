package cn.ray.agent.service.chat.tool;

import cn.ray.agent.model.LlmMessage;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 网页正文抓取工具（带纵深 SSRF 防护、手工逐跳重定向校验、字节上限与文本提纯）。
 */
@Slf4j
@Component
public class WebFetchTool implements AgentTool {

    private static final Pattern TITLE_PATTERN = Pattern.compile("<title[^>]*>(.*?)</title>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern SCRIPT_STYLE_PATTERN = Pattern.compile("<(script|style|noscript)[^>]*>.*?</\\1>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern HTML_TAG_PATTERN = Pattern.compile("<[^>]+>");

    private final SsrfGuard ssrfGuard;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Value("${ray.web-fetch.timeout-seconds:8}")
    private int timeoutSeconds = 8;

    @Value("${ray.web-fetch.max-bytes:524288}")
    private int maxBytes = 524288;

    @Value("${ray.web-fetch.max-chars:4000}")
    private int maxChars = 4000;

    @Value("${ray.web-fetch.max-redirects:3}")
    private int maxRedirects = 3;

    @Autowired
    public WebFetchTool(SsrfGuard ssrfGuard) {
        this(ssrfGuard, HttpClient.newBuilder()
                // 必须禁用自动重定向：否则攻击者可通过公开域名 302 跳转到 127.0.0.1 / 169.254.169.254
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(8))
                .build());
    }

    public WebFetchTool(SsrfGuard ssrfGuard, HttpClient httpClient) {
        this.ssrfGuard = ssrfGuard;
        this.httpClient = httpClient;
    }

    @Override
    public String name() {
        return "web_fetch";
    }

    @Override
    public String description() {
        return "抓取指定公开网页或技术文档 URL 的完整正文（当 web_search 返回摘要不够详细时使用，仅支持公开 http/https URL）。";
    }

    @Override
    public Map<String, Object> parameterSchema() {
        return Map.of(
                "type", "object",
                "properties", Map.of(
                        "url", Map.of("type", "string", "description", "要读取的公开网页 http/https URL")
                ),
                "required", List.of("url")
        );
    }

    @Override
    @SuppressWarnings("unchecked")
    public ToolResult execute(String argumentsJson) {
        try {
            Map<String, Object> args = objectMapper.readValue(argumentsJson, Map.class);
            String rawUrl = args.get("url") == null ? "" : String.valueOf(args.get("url")).trim();
            URI currentUri = ssrfGuard.validateUrl(rawUrl);

            HttpResponse<InputStream> response = null;
            for (int hop = 0; hop <= Math.max(0, maxRedirects); hop++) {
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(currentUri)
                        .header("User-Agent", "RayAgent-WebFetch/1.0")
                        .header("Accept", "text/html,application/xhtml+xml,text/plain,application/json;q=0.9")
                        .timeout(Duration.ofSeconds(Math.max(2, timeoutSeconds)))
                        .GET()
                        .build();

                response = httpClient.send(req, HttpResponse.BodyHandlers.ofInputStream());
                int status = response.statusCode();
                if (status >= 300 && status < 400) {
                    closeQuietly(response.body());
                    String location = response.headers().firstValue("Location").orElse("");
                    if (location.isBlank()) {
                        return failJson("目标网页返回重定向但缺少 Location 头");
                    }
                    if (hop == maxRedirects) {
                        return failJson("目标网页重定向次数超过上限（" + maxRedirects + "）");
                    }
                    URI nextUri = currentUri.resolve(location.trim());
                    // 每一跳重定向前都必须重新过一遍 SSRF 防护校验
                    currentUri = ssrfGuard.validateUri(nextUri);
                    continue;
                }
                break;
            }

            if (response == null) {
                return failJson("网页抓取未获得有效响应");
            }

            try (InputStream bodyStream = response.body()) {
                if (response.statusCode() != 200) {
                    return failJson("目标网页返回 HTTP " + response.statusCode());
                }
                String contentType = response.headers().firstValue("Content-Type").orElse("text/plain")
                        .toLowerCase(Locale.ROOT);
                if (!isSupportedTextType(contentType)) {
                    return failJson("不支持抓取非文本响应类型: " + contentType);
                }

                String rawBody = readCappedUtf8(bodyStream, Math.max(4096, maxBytes));
                String title = extractTitle(rawBody, currentUri.toString());
                String plainText = contentType.contains("html") ? htmlToPlainText(rawBody) : normalizeWhitespace(rawBody);
                String truncated = truncate(plainText, Math.max(200, maxChars));

                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("available", true);
                payload.put("url", currentUri.toString());
                payload.put("title", title);
                payload.put("content", truncated);

                LlmMessage.CitationItem citation = LlmMessage.CitationItem.builder()
                        .index(1)
                        .title(title)
                        .url(currentUri.toString())
                        .content(truncate(truncated, 300))
                        .build();
                return new ToolResult(objectMapper.writeValueAsString(payload), List.of(citation));
            }
        } catch (IllegalArgumentException ssrfOrBadUrl) {
            log.warn("[WebFetchTool] URL 被拦截或非法: {}", ssrfOrBadUrl.getMessage());
            return failJson(ssrfOrBadUrl.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return failJson("网页抓取被中断");
        } catch (Exception e) {
            log.warn("[WebFetchTool] 网页抓取异常: {}", e.getMessage());
            return failJson("目标网页暂不可达或读取失败");
        }
    }

    private ToolResult failJson(String error) {
        try {
            return ToolResult.textOnly(objectMapper.writeValueAsString(Map.of("available", false, "error", error)));
        } catch (Exception ignored) {
            return ToolResult.textOnly("{\"available\":false,\"error\":\"网页抓取失败\"}");
        }
    }

    private static boolean isSupportedTextType(String contentType) {
        return contentType.startsWith("text/")
                || contentType.contains("json")
                || contentType.contains("xml")
                || contentType.contains("javascript");
    }

    private static String readCappedUtf8(InputStream in, int maxBytes) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(16384, maxBytes));
        byte[] buf = new byte[4096];
        int remaining = maxBytes;
        int read;
        while (remaining > 0 && (read = in.read(buf, 0, Math.min(buf.length, remaining))) != -1) {
            out.write(buf, 0, read);
            remaining -= read;
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private static String extractTitle(String raw, String fallbackUrl) {
        Matcher m = TITLE_PATTERN.matcher(raw);
        if (m.find()) {
            String title = normalizeWhitespace(unescapeHtml(m.group(1)));
            if (!title.isEmpty()) {
                return truncate(title, 180);
            }
        }
        return fallbackUrl;
    }

    private static String htmlToPlainText(String html) {
        String stripped = SCRIPT_STYLE_PATTERN.matcher(html).replaceAll(" ");
        stripped = HTML_TAG_PATTERN.matcher(stripped).replaceAll(" ");
        return normalizeWhitespace(unescapeHtml(stripped));
    }

    private static String unescapeHtml(String text) {
        return text.replace("&nbsp;", " ")
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'");
    }

    private static String normalizeWhitespace(String text) {
        return text == null ? "" : text.replaceAll("\\s+", " ").trim();
    }

    private static String truncate(String text, int maxChars) {
        if (text == null || text.length() <= maxChars) {
            return text == null ? "" : text;
        }
        return text.substring(0, maxChars) + "…";
    }

    private static void closeQuietly(InputStream in) {
        if (in != null) {
            try {
                in.close();
            } catch (Exception ignored) {
            }
        }
    }
}
