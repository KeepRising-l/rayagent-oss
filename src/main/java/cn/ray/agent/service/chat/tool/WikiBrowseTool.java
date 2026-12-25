package cn.ray.agent.service.chat.tool;

import cn.ray.agent.entity.WikiPageEntity;
import cn.ray.agent.model.LlmMessage;
import cn.ray.agent.service.wiki.WikiService;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 自进化 Wiki 与个人盲区目录导航工具（Agent 模式只读工具）。
 * 让 Agent 先查看全局 Wiki 目录/盲区摘要，再按需阅读完整主题页或继续调 kb_search 翻原文切片。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class WikiBrowseTool implements AgentTool {

    private final WikiService wikiService;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Override
    public String name() {
        return "wiki_browse";
    }

    @Override
    public String description() {
        return "浏览或检索用户个人的自进化 Wiki 百科目录与历史顽固盲区主题页（支持 action=index 查看目录/盲区榜、action=search 按问题检索相关主题页、action=read 按 pageId 阅读全文）。当需要了解全局知识脉络或用户之前反复问过的盲区时优先调用。";
    }

    @Override
    public Map<String, Object> parameterSchema() {
        return Map.of(
                "type", "object",
                "properties", Map.of(
                        "action", Map.of("type", "string", "description", "操作类型：index / search / read", "default", "search"),
                        "query", Map.of("type", "string", "description", "当 action=search 时的查询关键词或问题"),
                        "pageId", Map.of("type", "integer", "description", "当 action=read 时的 Wiki 主题页 ID"),
                        "domain", Map.of("type", "string", "description", "可选：按知识域过滤")
                ),
                "required", List.of("action")
        );
    }

    @Override
    public ToolResult execute(String argumentsJson) {
        return ToolResult.textOnly("{\"available\":false,\"error\":\"缺少用户鉴权上下文，拒绝读取私有 Wiki\"}");
    }

    @Override
    @SuppressWarnings("unchecked")
    public ToolResult execute(String argumentsJson, AgentToolContext context) {
        if (context == null || context.userId() == null) {
            return execute(argumentsJson);
        }
        try {
            Map<String, Object> args = objectMapper.readValue(argumentsJson, Map.class);
            String action = args.get("action") == null ? "search" : String.valueOf(args.get("action")).trim().toLowerCase();

            if ("read".equals(action) && args.get("pageId") instanceof Number n) {
                WikiPageEntity page = wikiService.requirePage(context.userId(), n.longValue());
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("available", true);
                body.put("id", page.getId());
                body.put("title", page.getTitle());
                body.put("domain", page.getDomain());
                body.put("version", page.getVersion());
                body.put("askCount", page.getAskCount());
                body.put("masteryStatus", page.getMasteryStatus());
                body.put("contentMd", page.getContentMd());
                LlmMessage.CitationItem citation = LlmMessage.CitationItem.builder()
                        .title("Wiki《" + page.getTitle() + "》")
                        .content(page.getSummary())
                        .build();
                return new ToolResult(objectMapper.writeValueAsString(body), List.of(citation));
            }

            if ("index".equals(action)) {
                String domain = args.get("domain") == null ? null : String.valueOf(args.get("domain"));
                List<WikiPageEntity> pages = wikiService.listPages(context.userId(), domain, null, "ask_count", 20);
                List<Map<String, Object>> items = new ArrayList<>(pages.size());
                for (WikiPageEntity p : pages) {
                    items.add(Map.of(
                            "id", p.getId(),
                            "title", p.getTitle(),
                            "domain", p.getDomain(),
                            "askCount", p.getAskCount() == null ? 1 : p.getAskCount(),
                            "summary", p.getSummary() == null ? "" : p.getSummary()
                    ));
                }
                return ToolResult.textOnly(objectMapper.writeValueAsString(Map.of(
                        "available", true,
                        "count", items.size(),
                        "pages", items
                )));
            }

            String query = args.get("query") == null ? "" : String.valueOf(args.get("query")).trim();
            List<WikiService.WikiHit> hits = wikiService.searchRelevantPages(context.userId(), query, 4);
            List<Map<String, Object>> items = new ArrayList<>(hits.size());
            List<LlmMessage.CitationItem> citations = new ArrayList<>(hits.size());
            for (WikiService.WikiHit h : hits) {
                items.add(Map.of(
                        "id", h.id(),
                        "title", h.title(),
                        "domain", h.domain(),
                        "askCount", h.askCount(),
                        "summary", h.summary() == null ? "" : h.summary()
                ));
                citations.add(LlmMessage.CitationItem.builder()
                        .title("Wiki《" + h.title() + "》")
                        .content(h.summary())
                        .similarity(h.score())
                        .build());
            }
            return new ToolResult(objectMapper.writeValueAsString(Map.of(
                    "available", true,
                    "query", query,
                    "hits", items.size(),
                    "pages", items
            )), citations);
        } catch (Exception e) {
            log.warn("[WikiBrowseTool] Wiki 检索失败 userId={}: {}", context.userId(), e.getMessage());
            return ToolResult.textOnly("{\"available\":false,\"error\":\"Wiki 检索异常\"}");
        }
    }
}
