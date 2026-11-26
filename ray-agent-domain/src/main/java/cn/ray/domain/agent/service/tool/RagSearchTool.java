package cn.ray.domain.agent.service.tool;

import cn.ray.domain.agent.model.valobj.ToolContext;
import cn.ray.domain.agent.service.react.ContextWindow;
import cn.ray.domain.knowledge.adapter.port.ChunkRerankPort;
import cn.ray.domain.knowledge.adapter.port.KnowledgeSearchPort;
import cn.ray.domain.knowledge.model.valobj.KnowledgeChunk;
import cn.ray.domain.knowledge.service.rag.HybridRetriever;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 知识库检索工具 - 支持单路向量检索与 RAG V2 混合检索（HybridRetriever + ChunkRerankPort）
 *
 * <p>在 Agentic RAG 多跳场景下，ReactLoopAgent 可多次调用本工具（例如首跳未查全自动换关键词二跳检索），
 * 每次命中的分块会自动去重归集到 {@link #collectedChunks()}，供回答完成后组装结构化引用卡片。
 */
public class RagSearchTool implements Tool {

    private static final int DEFAULT_TOP_K = 3;
    private static final int DEFAULT_CANDIDATE_K = 10;
    private static final int MAX_RESULT_TOKENS = 4000;
    private static final int MAX_CHUNK_TOKENS = 1200;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final KnowledgeSearchPort knowledgeSearchPort;
    private final HybridRetriever hybridRetriever;
    private final ChunkRerankPort reranker;
    private final Collection<String> scopeTags;
    private final int candidateK;
    private final double minScore;
    private final List<KnowledgeChunk> collected = new CopyOnWriteArrayList<>();

    public RagSearchTool(KnowledgeSearchPort knowledgeSearchPort, double minScore) {
        this.knowledgeSearchPort = knowledgeSearchPort;
        this.hybridRetriever = null;
        this.reranker = null;
        this.scopeTags = null;
        this.candidateK = DEFAULT_CANDIDATE_K;
        this.minScore = minScore;
    }

    public RagSearchTool(HybridRetriever hybridRetriever,
                         ChunkRerankPort reranker,
                         Collection<String> scopeTags,
                         int candidateK,
                         double minScore) {
        this.knowledgeSearchPort = null;
        this.hybridRetriever = Objects.requireNonNull(hybridRetriever, "hybridRetriever");
        this.reranker = reranker;
        this.scopeTags = scopeTags == null ? null : List.copyOf(scopeTags);
        this.candidateK = Math.max(1, candidateK);
        this.minScore = minScore;
    }

    @Override
    public String name() {
        return "rag_search";
    }

    @Override
    public String description() {
        return "从知识库中检索与查询相关的文档片段。当用户提问需要查询知识库时使用此工具；若首轮检索结果不足，可改写关键词再次调用。";
    }

    @Override
    public Map<String, Object> parameterSchema() {
        return Map.of(
                "type", "object",
                "properties", Map.of(
                        "query", Map.of(
                                "type", "string",
                                "description", "检索查询文本"
                        ),
                        "topK", Map.of(
                                "type", "integer",
                                "description", "返回结果数量，默认3",
                                "default", DEFAULT_TOP_K
                        )
                ),
                "required", List.of("query")
        );
    }

    @Override
    public String execute(String arguments, ToolContext context) {
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> args = objectMapper.readValue(arguments, Map.class);
            String query = (String) args.get("query");
            if (query == null || query.isBlank()) {
                return toolError("缺少必填参数 query");
            }
            int topK = args.containsKey("topK") ? ((Number) args.get("topK")).intValue() : DEFAULT_TOP_K;
            topK = Math.max(1, Math.min(20, topK));
            Long userId = context.getUserId();

            List<KnowledgeChunk> chunks = retrieveChunks(query.trim(), topK, userId);
            recordChunks(chunks);

            List<Map<String, Object>> results = new ArrayList<>();
            boolean truncated = false;
            for (KnowledgeChunk c : chunks) {
                Map<String, Object> m = new LinkedHashMap<>();
                if (c.getChunkId() != null) m.put("chunkId", c.getChunkId());
                m.put("documentId", c.getDocumentId());
                if (c.getChunkIndex() != null) m.put("chunkIndex", c.getChunkIndex());
                m.put("title", c.getDocumentTitle());
                String rawContent = c.getContent() == null ? "" : c.getContent();
                String fittedContent = ContextWindow.truncateToBudget(rawContent, MAX_CHUNK_TOKENS);
                if (fittedContent.length() < rawContent.length()) {
                    truncated = true;
                    fittedContent = fittedContent + "…";
                }
                m.put("content", fittedContent);
                if (c.getChunkType() != null) m.put("chunkType", c.getChunkType());
                m.put("similarity", Math.round(c.getSimilarity() * 1000) / 1000.0);
                if (c.getKeywordScore() > 0) {
                    m.put("keywordScore", Math.round(c.getKeywordScore() * 1000) / 1000.0);
                }
                results.add(m);
                String candidateJson = objectMapper.writeValueAsString(Map.of(
                        "query", query,
                        "results", results,
                        "total", results.size(),
                        "truncated", truncated
                ));
                if (ContextWindow.estimateText(candidateJson) > MAX_RESULT_TOKENS && results.size() > 1) {
                    results.remove(results.size() - 1);
                    truncated = true;
                    break;
                }
            }

            return objectMapper.writeValueAsString(Map.of(
                    "query", query,
                    "results", results,
                    "total", results.size(),
                    "truncated", truncated
            ));
        } catch (Exception e) {
            return toolError(e.getMessage() == null ? "检索失败" : "检索失败: " + e.getMessage());
        }
    }

    /**
     * 将邻近分块精读等外部补充命中的分块合入本轮去重引用池
     */
    public void recordExternalChunks(Collection<KnowledgeChunk> extra) {
        recordChunks(extra);
    }

    /**
     * 获取本轮多跳检索累计命中的去重分块列表（保持首次命中顺序）
     */
    public List<KnowledgeChunk> collectedChunks() {
        return List.copyOf(collected);
    }

    private List<KnowledgeChunk> retrieveChunks(String query, int topK, Long userId) {
        if (hybridRetriever != null) {
            int poolSize = Math.max(topK, candidateK);
            List<KnowledgeChunk> fused = hybridRetriever.retrieve(
                    query, userId, scopeTags, poolSize, minScore, reranker == null ? topK : poolSize);
            if (reranker != null && !fused.isEmpty()) {
                return reranker.rerank(fused, query, topK);
            }
            return fused;
        }
        if (knowledgeSearchPort != null) {
            return knowledgeSearchPort.search(query, topK, minScore, userId, scopeTags);
        }
        return List.of();
    }

    private void recordChunks(Collection<KnowledgeChunk> chunks) {
        if (chunks == null || chunks.isEmpty()) return;
        for (KnowledgeChunk chunk : chunks) {
            if (chunk == null) continue;
            boolean exists = collected.stream().anyMatch(existing ->
                    (chunk.getChunkId() != null && Objects.equals(existing.getChunkId(), chunk.getChunkId()))
                            || (chunk.getChunkId() == null
                                && Objects.equals(existing.getDocumentId(), chunk.getDocumentId())
                                && Objects.equals(existing.getChunkIndex(), chunk.getChunkIndex())));
            if (!exists) {
                collected.add(chunk);
            }
        }
    }

    private String toolError(String message) {
        try {
            return objectMapper.writeValueAsString(Map.of("error", message));
        } catch (Exception ignored) {
            return "{\"error\":\"检索失败\"}";
        }
    }
}
