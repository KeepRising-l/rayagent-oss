package cn.ray.runtime.infrastructure.adapter.port.search;

import cn.ray.application.admin.service.SystemConfigService;
import cn.ray.application.security.OutboundUrlPolicy;
import cn.ray.domain.agent.adapter.port.WebFetchPort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 安全公开网页正文抓取适配器（实现 {@link WebFetchPort}）
 *
 * <p>四道防线：
 * <ol>
 *   <li>SSRF 校验：复用 {@link OutboundUrlPolicy#requireSafePublicWebUrl} 拦截内网、链路本地与非 80/443 端口；</li>
 *   <li>手动重定向校验：显式禁用自动跟随（{@code Redirect.NEVER}），每跳重检目标 URL 防 302 绕过；</li>
 *   <li>超时与流式字节封顶：受单次工具超时约束，流式读取达到 {@code maxBytes} 立即停止防 OOM；</li>
 *   <li>文本类 MIME 过滤与轻量 HTML 正文提取。</li>
 * </ol>
 */
@Slf4j
@Component
public class HttpWebFetchAdapter implements WebFetchPort {

    private static final Pattern TITLE_PATTERN =
            Pattern.compile("(?is)<title\\b[^>]*>(.*?)</title>");
    private static final Pattern STRIP_NOISE_PATTERN =
            Pattern.compile("(?is)<!--.*?-->|<script\\b[^>]*>.*?</script>|<style\\b[^>]*>.*?</style>|<noscript\\b[^>]*>.*?</noscript>|<svg\\b[^>]*>.*?</svg>");
    private static final Pattern BLOCK_BREAK_PATTERN =
            Pattern.compile("(?is)</?(?:p|div|section|article|header|footer|aside|main|li|tr|h[1-6]|blockquote|pre)\\b[^>]*>|<br\\s*/?>");
    private static final Pattern ALL_TAGS_PATTERN = Pattern.compile("(?s)<[^>]+>");
    private static final Pattern CHARSET_PATTERN = Pattern.compile("(?i)charset\\s*=\\s*[\"']?([A-Za-z0-9._-]+)");

    @Value("${search.fetch.request-timeout-seconds:8}")
    private int requestTimeoutSeconds = 8;

    @Value("${search.fetch.max-bytes:524288}")
    private int maxBytes = 524_288;

    @Value("${search.fetch.max-redirects:3}")
    private int maxRedirects = 3;

    @Value("${search.fetch.allow-private-endpoints:false}")
    private boolean allowPrivateEndpoints = false;

    @Autowired(required = false)
    private SystemConfigService systemConfigService;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @Override
    public FetchedPage fetch(String url) {
        if (systemConfigService != null && !systemConfigService.isToolEnabled("web_search")) {
            throw new IllegalStateException("联网工具已被管理员停用");
        }
        String currentUrl = url;
        int redirectLimit = Math.max(0, maxRedirects);

        for (int hop = 0; hop <= redirectLimit; hop++) {
            String safeUrl = OutboundUrlPolicy.requireSafePublicWebUrl(currentUrl, allowPrivateEndpoints);
            URI requestUri = stripFragment(safeUrl);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(requestUri)
                    .header("User-Agent", "RayAgent-WebFetch/1.0")
                    .header("Accept", "text/html,application/xhtml+xml,text/plain,application/json,application/xml;q=0.9,*/*;q=0.1")
                    .GET()
                    .timeout(Duration.ofSeconds(Math.max(1, requestTimeoutSeconds)))
                    .build();

            HttpResponse<InputStream> response;
            try {
                response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("网页请求被中断", e);
            } catch (IOException e) {
                throw new RuntimeException("网页连接失败: " + e.getMessage(), e);
            }

            int status = response.statusCode();
            if (isRedirectStatus(status)) {
                closeQuietly(response.body());
                if (hop == redirectLimit) {
                    throw new IllegalStateException("网页重定向次数过多");
                }
                Optional<String> location = response.headers().firstValue("Location");
                if (location.isEmpty() || location.get().isBlank()) {
                    throw new IllegalStateException("网页重定向缺少 Location 头");
                }
                currentUrl = requestUri.resolve(location.get().trim()).toString();
                continue;
            }

            if (status < 200 || status >= 300) {
                closeQuietly(response.body());
                throw new IllegalStateException("目标网页返回 HTTP " + status);
            }

            String contentType = response.headers().firstValue("Content-Type").orElse("text/plain");
            validateTextContentType(contentType);

            ReadOutcome outcome = readLimited(response.body(), Math.max(1024, maxBytes));
            Charset charset = resolveCharset(contentType);
            String raw = new String(outcome.bytes(), charset);

            String title = "";
            String text = raw;
            if (looksLikeHtml(contentType, raw)) {
                title = extractTitle(raw);
                text = extractTextFromHtml(raw);
            } else {
                text = normalizeWhitespace(raw);
            }

            log.info("[WebFetch] status={} hops={} bytes={} truncated={}", status, hop, outcome.bytes().length, outcome.truncated());
            return new FetchedPage(safeUrl, title, text, contentType, outcome.truncated());
        }
        throw new IllegalStateException("网页重定向次数过多");
    }

    private static URI stripFragment(String url) {
        URI uri = URI.create(url);
        if (uri.getRawFragment() == null) {
            return uri;
        }
        int hashIdx = url.indexOf('#');
        return hashIdx >= 0 ? URI.create(url.substring(0, hashIdx)) : uri;
    }

    private static boolean isRedirectStatus(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    private static void validateTextContentType(String contentType) {
        if (contentType == null || contentType.isBlank()) {
            return;
        }
        String mime = contentType.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
        boolean allowed = mime.startsWith("text/")
                || "application/json".equals(mime)
                || "application/xml".equals(mime)
                || "application/xhtml+xml".equals(mime)
                || mime.endsWith("+json")
                || mime.endsWith("+xml");
        if (!allowed) {
            throw new IllegalStateException("暂不支持非文本网页类型: " + mime);
        }
    }

    private static ReadOutcome readLimited(InputStream in, int maxBytes) {
        try (in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, 16384));
            byte[] buf = new byte[8192];
            int total = 0;
            boolean truncated = false;
            int read;
            while ((read = in.read(buf)) != -1) {
                int remaining = maxBytes - total;
                if (read > remaining) {
                    if (remaining > 0) {
                        out.write(buf, 0, remaining);
                    }
                    truncated = true;
                    break;
                }
                out.write(buf, 0, read);
                total += read;
            }
            return new ReadOutcome(out.toByteArray(), truncated);
        } catch (IOException e) {
            throw new RuntimeException("读取网页正文失败: " + e.getMessage(), e);
        }
    }

    private static Charset resolveCharset(String contentType) {
        if (contentType != null) {
            Matcher m = CHARSET_PATTERN.matcher(contentType);
            if (m.find()) {
                try {
                    return Charset.forName(m.group(1));
                } catch (Exception ignored) {
                }
            }
        }
        return StandardCharsets.UTF_8;
    }

    private static boolean looksLikeHtml(String contentType, String body) {
        if (contentType != null) {
            String lower = contentType.toLowerCase(Locale.ROOT);
            if (lower.contains("text/html") || lower.contains("application/xhtml")) {
                return true;
            }
        }
        String head = body.substring(0, Math.min(body.length(), 512)).toLowerCase(Locale.ROOT);
        return head.contains("<html") || head.contains("<!doctype html") || head.contains("<body");
    }

    static String extractTitle(String html) {
        Matcher m = TITLE_PATTERN.matcher(html);
        if (!m.find()) {
            return "";
        }
        return decodeHtmlEntities(ALL_TAGS_PATTERN.matcher(m.group(1)).replaceAll(" "))
                .replaceAll("\\s+", " ")
                .trim();
    }

    static String extractTextFromHtml(String html) {
        String withoutNoise = STRIP_NOISE_PATTERN.matcher(html).replaceAll(" ");
        String withBreaks = BLOCK_BREAK_PATTERN.matcher(withoutNoise).replaceAll("\n");
        String plain = ALL_TAGS_PATTERN.matcher(withBreaks).replaceAll(" ");
        return normalizeWhitespace(decodeHtmlEntities(plain));
    }

    private static String decodeHtmlEntities(String text) {
        return text.replace("&nbsp;", " ")
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&#x27;", "'");
    }

    private static String normalizeWhitespace(String text) {
        return text.replace("\r\n", "\n")
                .replace('\r', '\n')
                .replaceAll("[ \\t\\f]+", " ")
                .replaceAll(" *\\n *", "\n")
                .replaceAll("\\n{3,}", "\n\n")
                .trim();
    }

    private static void closeQuietly(InputStream in) {
        if (in != null) {
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }
    }

    private record ReadOutcome(byte[] bytes, boolean truncated) {}
}
