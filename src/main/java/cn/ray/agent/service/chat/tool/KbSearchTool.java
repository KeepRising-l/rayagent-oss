package cn.ray.agent.service.chat.tool;

import cn.ray.agent.model.LlmMessage;
import cn.ray.agent.model.RagChunk;
import cn.ray.agent.service.kb.rag.ChunkReranker;
import cn.ray.agent.service.kb.rag.HybridRetriever;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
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
    private final ChunkReranker chunkReranker;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Value("${rag.candidate-k:12}")
    private int candidateK = 12;

    @Value("${rag.top-k:5}")
    private int defaultTopK = 5;

    @Value("${rag.min-score:0.45}")
    private double minScore = 0.45;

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
            int limit = Math.max(1, defaultTopK);
            if (args.get("topK") instanceof Number n && n.intValue() > 0) {
                limit = Math.min(8, n.intValue());
            }

            // 会话本身若已限定 scopeTag，绝不允许模型借由入参放宽范围；仅当会话为 ALL 时才支持按入参 tag 细化
            Collection<String> scopeTags = resolveScopeTags(context.scopeTag(), args.get("tag"));

            List<RagChunk> candidates = hybridRetriever.retrieve(
                    query, context.userId(), scopeTags, Math.max(limit, candidateK), minScore, Math.max(limit, candidateK));
            List<RagChunk> topChunks = chunkReranker.rerank(candidates, query, limit);

            List<Map<String, Object>> modelItems = new ArrayList<>(topChunks.size());
            List<LlmMessage.CitationItem> citations = new ArrayList<>(topChunks.size());
            for (int i = 0; i < topChunks.size(); i++) {
                RagChunk chunk = topChunks.get(i);
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("documentTitle", chunk.getDocumentTitle());
                item.put("chunkIndex", chunk.getChunkIndex());
                item.put("content", chunk.getContent());
                modelItems.add(item);

                citations.add(LlmMessage.CitationItem.builder()
                        .index(i + 1)
                        .documentId(chunk.getDocumentId())
                        .chunkId(chunk.getChunkId())
                        .title(chunk.getDocumentTitle())
                        .content(chunk.getContent())
                        .similarity(chunk.getSimilarity() > 0 ? chunk.getSimilarity() : chunk.getRerankScore())
                        .build());
            }

            String json = objectMapper.writeValueAsString(Map.of(
                    "available", true,
                    "query", query,
                    "hits", modelItems.size(),
                    "results", modelItems
            ));
            return new ToolResult(json, citations);
        } catch (Exception e) {
            log.warn("[KbSearchTool] 个人知识库检索失败 userId={}: {}", context.userId(), e.getMessage());
            return ToolResult.textOnly("{\"available\":false,\"error\":\"个人知识库检索异常\"}");
        }
    }

    private static Collection<String> resolveScopeTags(String sessionScope, Object requestedTag) {
        if (sessionScope != null && !sessionScope.isBlank() && !"ALL".equalsIgnoreCase(sessionScope)) {
            return List.of(sessionScope.trim());
        }
        if (requestedTag != null) {
            String tag = String.valueOf(requestedTag).trim();
            if (!tag.isEmpty() && !"ALL".equalsIgnoreCase(tag)) {
                return List.of(tag);
            }
        }
        return List.of();
    }
}
