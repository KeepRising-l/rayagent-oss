package cn.ray.domain.agent.service.tool;

import cn.ray.domain.agent.adapter.port.WebFetchPort;
import cn.ray.domain.agent.model.valobj.ToolContext;
import cn.ray.domain.agent.service.react.ContextWindow;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 安全网页正文抓取工具（web_fetch）
 *
 * <p>配合 {@link WebSearchTool} 使用：搜索摘要不足时按需精读公开网页正文，
 * 返回前按 {@link ContextWindow#truncateToBudget(String, int)} 严控 Token 体积。
 */
public class WebFetchTool implements Tool {

    private static final int DEFAULT_MAX_TOKENS = 2500;
    private static final int MIN_TOKENS = 300;
    private static final int MAX_TOKENS = 3500;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final WebFetchPort webFetchPort;

    public WebFetchTool(WebFetchPort webFetchPort) {
        this.webFetchPort = webFetchPort;
    }

    @Override
    public String name() {
        return "web_fetch";
    }

    @Override
    public String description() {
        return "读取指定公开网页的正文内容。当 web_search 返回的摘要不够详细（如官方文档参数、代码示例、长文细节）时调用；仅传公开 http/https 链接，不用于访问内网地址。";
    }

    @Override
    public Map<String, Object> parameterSchema() {
        return Map.of(
                "type", "object",
                "properties", Map.of(
                        "url", Map.of(
                                "type", "string",
                                "description", "要读取的公开网页 http/https URL"
                        ),
                        "maxTokens", Map.of(
                                "type", "integer",
                                "description", "返回正文的 Token 预算，默认 2500（范围 300~3500）",
                                "default", DEFAULT_MAX_TOKENS,
                                "minimum", MIN_TOKENS,
                                "maximum", MAX_TOKENS
                        )
                ),
                "required", List.of("url")
        );
    }

    @Override
    public String execute(String arguments, ToolContext context) {
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> args = objectMapper.readValue(arguments, Map.class);
            String url = args.get("url") instanceof String s ? s.trim() : "";
            if (url.isEmpty() || url.length() > 2048) {
                return errorJson("请提供非空且不超过 2048 字符的公开 http/https URL");
            }

            int maxTokens = DEFAULT_MAX_TOKENS;
            if (args.get("maxTokens") instanceof Number num) {
                maxTokens = Math.max(MIN_TOKENS, Math.min(MAX_TOKENS, num.intValue()));
            }

            WebFetchPort.FetchedPage page = webFetchPort.fetch(url);
            String rawContent = page.content() == null ? "" : page.content();
            String fitted = ContextWindow.truncateToBudget(rawContent, maxTokens);
            boolean truncatedByTokens = fitted.length() < rawContent.length();

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("available", true);
            result.put("url", page.finalUrl() == null || page.finalUrl().isBlank() ? url : page.finalUrl());
            result.put("title", page.title() == null ? "" : page.title());
            result.put("content", fitted);
            result.put("truncated", page.truncatedByBytes() || truncatedByTokens);
            return objectMapper.writeValueAsString(result);
        } catch (IllegalArgumentException | IllegalStateException e) {
            return errorJson(safeReason(e.getMessage(), "目标网页不可访问"));
        } catch (Exception e) {
            return errorJson("读取网页失败，请稍后重试或改用搜索摘要");
        }
    }

    private String errorJson(String message) {
        try {
            return objectMapper.writeValueAsString(Map.of(
                    "available", false,
                    "error", message
            ));
        } catch (Exception ignored) {
            return "{\"available\":false,\"error\":\"读取网页失败\"}";
        }
    }

    private static String safeReason(String msg, String fallback) {
        if (msg == null || msg.isBlank()) {
            return fallback;
        }
        String clean = msg.replaceAll("\\s+", " ").trim();
        return clean.length() <= 160 ? clean : clean.substring(0, 160) + "...";
    }
}
