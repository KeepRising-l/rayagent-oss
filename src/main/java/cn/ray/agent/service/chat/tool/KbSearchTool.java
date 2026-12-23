package cn.ray.agent.service.chat.tool;

import cn.ray.agent.model.RagChunk;
import cn.ray.agent.service.kb.rag.HybridRetriever;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 个人知识库混合检索工具（使 Agent 模式也能主动检索用户私有文档并与 web_search / web_fetch 联动）。
 *
 * 安全铁律：userId 与受限 scopeTag 必须从 AgentToolContext 取值，绝不允许模型传 JSON 参数覆盖越权查他人知识库！
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class KbSearchTool implements AgentTool {

    private final HybridRetriever hybridRetriever;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Override
    public String name() {
        return "kb_search";
    }

    @Override
    public String description() {
        return "检索当前用户个人知识库中的文档笔记与技术资料（支持语义向量与 BM25 混合精排）。当用户询问个人资料、项目笔记或内部文档时优先调用。";
    }

    @Override
    public Map<String, Object> parameterSchema() {
        return Map.of(
                "type", "object",
                "properties", Map.of(
                        "query", Map.of("type", "string", "description", "知识库检索关键词或完整问题"),
                        "topK", Map.of("type", "integer", "description", "返回最相关分块条数（1~8）", "default", 5),
                        "tag", Map.of("type", "string", "description", "可选：限定检索特定知识库分类标签")
                ),
                "required", List.of("query")
        );
    }

    @Override
    public ToolResult execute(String argumentsJson) {
        return ToolResult.textOnly("{\"available\":false,\"error\":\"缺少用户鉴权上下文，拒绝检索私有知识库\"}");
    }

    @Override
    @SuppressWarnings("unchecked")
    public ToolResult execute(String argumentsJson, AgentToolContext context) {
        if (context == null || context.userId() == null) {
            return execute(argumentsJson);
        }
        try {
            Map<String, Object> args = objectMapper.readValue(argumentsJson, Map.class);
            String query = args.get("query") == null ? "" : String.valueOf(args.get("query")).trim();
            if (query.isEmpty()) {
                return ToolResult.textOnly("{\"available\":false,\"error\":\"检索查询词不能为空\"}");
            }
            Integer requestedTopK = null;
            if (args.get("topK") instanceof Number n && n.intValue() > 0) {
                requestedTopK = Math.min(8, n.intValue());
            }
            String requestedTag = args.get("tag") == null ? null : String.valueOf(args.get("tag"));

            // 会话作用域约束、默认参数与精排引用组装全部交由 HybridRetriever 统一兜底
            HybridRetriever.RetrievalResult retrieved = hybridRetriever.search(
                    HybridRetriever.RetrievalRequest.of(query, context.userId(), context.scopeTag(), requestedTag, requestedTopK));

            List<RagChunk> topChunks = retrieved.chunks();
            List<Map<String, Object>> modelItems = new ArrayList<>(topChunks.size());
            for (RagChunk chunk : topChunks) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("documentTitle", chunk.getDocumentTitle());
                item.put("chunkIndex", chunk.getChunkIndex());
                item.put("content", chunk.getContent());
                modelItems.add(item);
            }

            String json = objectMapper.writeValueAsString(Map.of(
                    "available", true,
                    "query", query,
                    "hits", modelItems.size(),
                    "results", modelItems
            ));
            return new ToolResult(json, retrieved.citations());
        } catch (Exception e) {
            log.warn("[KbSearchTool] 个人知识库检索失败 userId={}: {}", context.userId(), e.getMessage());
            return ToolResult.textOnly("{\"available\":false,\"error\":\"个人知识库检索异常\"}");
        }
    }
}
