package cn.ray.agent.service.chat.tool;

import cn.ray.agent.client.TavilyClient;
import cn.ray.agent.model.LlmMessage;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Slf4j
@Component
@RequiredArgsConstructor
public class WebSearchTool implements AgentTool {

    /**
     * 为什么要限制单条网页摘要最多 600 字？
     * 搜索引擎返回的正文动辄数千字，5 条拼起来就有上万 Token，不仅拖慢下一轮模型推理，
     * 还容易撑爆上下文窗口；截断到 600 字足够模型提炼事实，同时保留完整 URL 作为引用卡片。
     */
    private static final int MAX_SNIPPET_CHARS = 600;

    private final TavilyClient tavilyClient;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Override
    public String name() {
        return "web_search";
    }

    @Override
    public String description() {
        return "搜索互联网上的实时网页信息与公开图片（如最新技术动态、新闻、官方文档、实景照片/配图）。返回网页标题、URL、摘要以及真实可用的公开图片直链列表（images）。";
    }

    @Override
    public Map<String, Object> parameterSchema() {
        return Map.of(
                "type", "object",
                "properties", Map.of(
                        "query", Map.of("type", "string", "description", "搜索关键词"),
                        "numResults", Map.of("type", "integer", "description", "返回网页条数（1~5）", "default", 5),
                        "includeImages", Map.of("type", "boolean", "description", "是否同时搜集公开图片直链，默认 true", "default", true)
                ),
                "required", List.of("query")
        );
    }

    @Override
    @SuppressWarnings("unchecked")
    public ToolResult execute(String argumentsJson) {
        try {
            Map<String, Object> args = objectMapper.readValue(argumentsJson, Map.class);
            String query = args.get("query") == null ? "" : String.valueOf(args.get("query")).trim();
            if (query.isEmpty()) {
                return ToolResult.textOnly("{\"available\":false,\"error\":\"搜索关键词不能为空\"}");
            }
            int numResults = 5;
            if (args.get("numResults") instanceof Number n && n.intValue() > 0) {
                numResults = Math.min(5, n.intValue());
            }
            boolean includeImages = !(args.get("includeImages") instanceof Boolean b && !b);

            TavilyClient.SearchResponse searchResp = tavilyClient.searchWithImages(query, numResults, includeImages);
            List<TavilyClient.SearchHit> hits;
            List<TavilyClient.SearchImage> images;
            if (searchResp != null) {
                hits = searchResp.hits() == null ? List.of() : searchResp.hits();
                images = searchResp.images() == null ? List.of() : searchResp.images();
            } else {
                // 兼容仅 Mock 了旧版 search(query, numResults) 的单元测试
                hits = tavilyClient.search(query, numResults);
                images = List.of();
            }

            List<Map<String, Object>> modelItems = new ArrayList<>();
            List<Map<String, Object>> modelImages = new ArrayList<>();
            List<LlmMessage.CitationItem> citations = new ArrayList<>();

            int idx = 1;
            for (TavilyClient.SearchHit hit : hits) {
                if (hit.url() == null || hit.url().isBlank()) {
                    continue;
                }
                String snippet = truncate(hit.content(), MAX_SNIPPET_CHARS);
                String title = truncate(hit.title(), 200);

                Map<String, Object> item = new LinkedHashMap<>();
                item.put("title", title);
                item.put("url", hit.url());
                item.put("content", snippet);
                modelItems.add(item);

                citations.add(LlmMessage.CitationItem.builder()
                        .index(idx++)
                        .title(title)
                        .url(hit.url())
                        .content(snippet)
                        .similarity(hit.score())
                        .build());
            }

            for (TavilyClient.SearchImage img : images) {
                if (img.url() == null || img.url().isBlank()) {
                    continue;
                }
                Map<String, Object> imgItem = new LinkedHashMap<>();
                imgItem.put("url", img.url());
                imgItem.put("alt", img.description() == null || img.description().isBlank()
                        ? query + " 相关图片"
                        : truncate(img.description(), 160));
                modelImages.add(imgItem);
            }

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("available", true);
            payload.put("query", query);
            payload.put("results", modelItems);
            if (!modelImages.isEmpty()) {
                payload.put("images", modelImages);
            }
            String json = objectMapper.writeValueAsString(payload);
            return new ToolResult(json, citations);
        } catch (Exception e) {
            // 为什么工具报错不直接往上抛异常炸掉整轮对话？
            // 把失败原因包装成结构化 JSON 返回给大模型（作为 Observation），
            // 模型看到 available=false 后就能体面地告诉用户“当前联网搜索不可用，以下基于已有知识回答”，不会白屏报错。
            log.warn("[WebSearchTool] 搜索执行失败: {}", e.getMessage());
            return ToolResult.textOnly("{\"available\":false,\"error\":\"联网搜索暂不可用，请勿编造实时数据并如实告知用户\"}");
        }
    }

    private static String truncate(String text, int maxChars) {
        if (text == null) {
            return "";
        }
        String trimmed = text.strip();
        return trimmed.length() <= maxChars ? trimmed : trimmed.substring(0, maxChars) + "…";
    }
}
