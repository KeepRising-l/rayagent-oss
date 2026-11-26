package cn.ray.domain.agent.service.tool;

import cn.ray.domain.agent.service.react.ContextWindow;

import cn.ray.domain.agent.model.valobj.ToolContext;
import cn.ray.domain.agent.adapter.port.WebSearchPort;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.*;

/**
 * 网络搜索工具 - 智能问答模式唯一数据源（REQ-V2 / F-51）
 *
 * <p>通过 {@link WebSearchPort} 调 Tavily 等搜索源；本类只负责参数解析与结果 JSON 化。
 * <p>不可用时返回明确 error/available=false，<b>不伪造结果</b>（避免模型把假数据当真反复重试）。
 */
public class WebSearchTool implements Tool {

    private static final int DEFAULT_NUM_RESULTS = 5;
    private static final int MAX_RESULT_TOKENS = 4000;

    /**
     * 单条结果的摘要上限（字符）。
     *
     * <p>Tavily 的 content 经常是一两千字的整段正文，5 条就能到两三万 UTF-8 字节，
     * 直接顶爆 {@link ContextWindow} 的输入预算（预算是按字节估的），表现为
     * "当前问题或工具结果超出上下文预算"。截断后仍保留足够判断依据，引用链接不受影响。
     */
    private static final int MAX_CONTENT_CHARS = 600;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final WebSearchPort webSearchPort;

    public WebSearchTool(WebSearchPort webSearchPort) {
        this.webSearchPort = webSearchPort;
    }

    @Override
    public String name() {
        return "web_search";
    }

    @Override
    public String description() {
        return "搜索并核实公开信息。用户要图片、照片、配图时必须设置 includeImages=true，返回真实图片URL和说明；普通搜索返回网页标题、URL和摘要。相对时间按当前日期转换为明确范围。";
    }

    @Override
    public Map<String, Object> parameterSchema() {
        return Map.of(
                "type", "object",
                "properties", Map.of(
                        "query", Map.of(
                                "type", "string",
                                "description", "搜索查询文本"
                        ),
                        "includeImages", Map.of("type", "boolean", "description", "需要图片时设为true", "default", false),
                        "numResults", Map.of(
                                "type", "integer",
                                "description", "返回结果数量，默认且最多5条",
                                "default", DEFAULT_NUM_RESULTS,
                                "minimum", 1,
                                "maximum", DEFAULT_NUM_RESULTS
                        )
                ),
                "required", List.of("query")
        );
    }

    /** 截断摘要，避免单条结果吃掉整个输入预算 */
    private static String truncate(String text, int maxChars) {
        if (text == null) return "";
        String trimmed = text.strip();
        if (trimmed.length() <= maxChars) return trimmed;
        int end = Character.isHighSurrogate(trimmed.charAt(maxChars - 1)) ? maxChars - 1 : maxChars;
        return trimmed.substring(0, end) + "…";
    }

    @Override
    public String execute(String arguments, ToolContext context) {
        try {
            Map<String, Object> args = objectMapper.readValue(arguments, Map.class);
            String query = (String) args.get("query");
            if (query == null || query.isBlank() || query.length() > 512) {
                return "{\"available\":false,\"error\":\"请使用非空且不超过512字符的搜索关键词\"}";
            }
            int numResults = args.containsKey("numResults")
                    ? ((Number) args.get("numResults")).intValue()
                    : DEFAULT_NUM_RESULTS;
            numResults = numResults <= 0 ? DEFAULT_NUM_RESULTS : Math.min(DEFAULT_NUM_RESULTS, numResults);

            boolean includeImages = Boolean.TRUE.equals(args.get("includeImages"));
            var response = includeImages ? webSearchPort.search(query, numResults, true)
                    : new WebSearchPort.SearchResult(webSearchPort.search(query, numResults), List.of());
            List<WebSearchPort.WebSearchHit> hits = response.results();

            // 组装给 LLM 看的结果：URL 必带，供回答末尾做来源列表（REQ-V2 引用形态）
            List<Map<String, Object>> results = new ArrayList<>();
            boolean truncated = hits.size() > numResults;
            for (WebSearchPort.WebSearchHit hit : hits) {
                if (results.size() >= numResults) break;
                // URL 不截断成无效地址，异常超长地址整条跳过。
                if (hit.url() == null || hit.url().length() > 2048) { truncated = true; continue; }
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("title", truncate(hit.title(), 200));
                m.put("url", hit.url());
                m.put("content", truncate(hit.content(), MAX_CONTENT_CHARS));
                results.add(m);
                if (ContextWindow.estimateText(searchResult(query, results, false)) > MAX_RESULT_TOKENS) {
                    results.remove(results.size() - 1);
                    truncated = true;
                    break;
                }
                truncated |= (hit.content() != null && hit.content().strip().length() > MAX_CONTENT_CHARS)
                        || (hit.title() != null && hit.title().strip().length() > 200);
            }

            var images = new ArrayList<Map<String, Object>>();
            for (var image : response.images()) {
                if (images.size() >= 6) break;
                images.add(Map.of("url", image.url(), "description", truncate(image.description(), 500)));
                if (ContextWindow.estimateText(objectMapper.writeValueAsString(images))
                        + ContextWindow.estimateText(searchResult(query, results, truncated)) > MAX_RESULT_TOKENS) {
                    images.remove(images.size() - 1);
                    truncated = true;
                    break;
                }
            }
            return objectMapper.writeValueAsString(Map.of("available", true, "query", query,
                    "results", results, "total", results.size(), "images", images, "truncated", truncated));
        } catch (Exception e) {
            // 明确失败：让模型如实告知用户「联网搜索暂不可用」，禁止编造（V2 §9）
            try {
                return objectMapper.writeValueAsString(Map.of(
                        "available", false,
                        "error", "联网搜索暂不可用，请稍后重试"
                ));
            } catch (Exception ex) {
                return "{\"available\": false, \"error\": \"联网搜索暂不可用\"}";
            }
        }
    }

    private String searchResult(String query, List<Map<String, Object>> results, boolean truncated) throws Exception {
        return objectMapper.writeValueAsString(Map.of("available", true, "query", query,
                "results", results, "total", results.size(), "truncated", truncated));
    }
}
