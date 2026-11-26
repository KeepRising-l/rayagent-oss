package cn.ray.domain.agent.service.tool;

import cn.ray.domain.agent.model.valobj.ToolContext;
import cn.ray.domain.agent.service.react.ContextWindow;
import cn.ray.domain.knowledge.adapter.port.DocumentReadPort;
import cn.ray.domain.knowledge.model.valobj.KnowledgeChunk;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.*;

/**
 * 知识库邻近分块精读工具（kb_read_neighbor）
 *
 * <p>当 {@code rag_search} 命中的长笔记片段在边界处被切分时，模型可按
 * {@code (documentId, chunkIndex)} 读取目标分块前后 1~2 块以补全上下文。
 * {@code userId} 与 {@code scopeTags} 强制由服务端注入，模型参数无法越权跨用户或跨作用域读库。
 */
public class KbReadNeighborTool implements Tool {

    private static final int DEFAULT_WINDOW = 1;
    private static final int MAX_WINDOW = 2;
    private static final int MAX_RESULT_TOKENS = 3000;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final DocumentReadPort documentReadPort;
    private final Collection<String> scopeTags;
    private final RagSearchTool ragSearchTool;

    public KbReadNeighborTool(DocumentReadPort documentReadPort,
                              Collection<String> scopeTags,
                              RagSearchTool ragSearchTool) {
        this.documentReadPort = Objects.requireNonNull(documentReadPort, "documentReadPort");
        this.scopeTags = scopeTags == null ? null : List.copyOf(scopeTags);
        this.ragSearchTool = ragSearchTool;
    }

    @Override
    public String name() {
        return "kb_read_neighbor";
    }

    @Override
    public String description() {
        return "按文档 ID 和分块序号读取知识库文档的前后邻近分块。当 rag_search 命中的片段前后文被截断时使用，窗口默认前后各 1 块，最多 2 块。";
    }

    @Override
    public Map<String, Object> parameterSchema() {
        return Map.of(
                "type", "object",
                "properties", Map.of(
                        "documentId", Map.of(
                                "type", "integer",
                                "description", "rag_search 返回结果中的 documentId"
                        ),
                        "chunkIndex", Map.of(
                                "type", "integer",
                                "description", "rag_search 返回结果中的 chunkIndex（分块序号，从 0 开始）"
                        ),
                        "window", Map.of(
                                "type", "integer",
                                "description", "向前和向后扩展读取的分块数，默认 1，最多 2",
                                "default", DEFAULT_WINDOW,
                                "minimum", 0,
                                "maximum", MAX_WINDOW
                        )
                ),
                "required", List.of("documentId", "chunkIndex")
        );
    }

    @Override
    public String execute(String arguments, ToolContext context) {
        try {
            if (context == null || context.getUserId() == null) {
                return toolError("缺少用户身份上下文，拒绝读取");
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> args = objectMapper.readValue(arguments, Map.class);
            if (!(args.get("documentId") instanceof Number docNum) || !(args.get("chunkIndex") instanceof Number idxNum)) {
                return toolError("缺少有效的必填参数 documentId 或 chunkIndex");
            }
            long documentId = docNum.longValue();
            int chunkIndex = idxNum.intValue();
            if (documentId <= 0 || chunkIndex < 0) {
                return toolError("documentId 必须为正整数且 chunkIndex 不能为负数");
            }
            int window = args.get("window") instanceof Number w ? w.intValue() : DEFAULT_WINDOW;
            window = Math.max(0, Math.min(MAX_WINDOW, window));

            List<DocumentReadPort.ChunkNeighbor> neighbors = documentReadPort.readNeighbors(
                    documentId, context.getUserId(), chunkIndex, window, scopeTags);

            List<Map<String, Object>> items = new ArrayList<>();
            List<KnowledgeChunk> externalCitations = new ArrayList<>();
            boolean truncated = false;
            for (DocumentReadPort.ChunkNeighbor n : neighbors) {
                Map<String, Object> item = new LinkedHashMap<>();
                if (n.chunkId() != null) item.put("chunkId", n.chunkId());
                item.put("documentId", n.documentId());
                item.put("title", n.documentTitle());
                item.put("chunkIndex", n.chunkIndex());
                String raw = n.content() == null ? "" : n.content();
                String fitted = ContextWindow.truncateToBudget(raw, 1000);
                if (fitted.length() < raw.length()) {
                    truncated = true;
                    fitted = fitted + "…";
                }
                item.put("content", fitted);
                if (n.chunkType() != null) item.put("chunkType", n.chunkType());
                items.add(item);

                String probeJson = objectMapper.writeValueAsString(Map.of(
                        "documentId", documentId,
                        "centerChunkIndex", chunkIndex,
                        "chunks", items,
                        "total", items.size(),
                        "truncated", truncated
                ));
                if (ContextWindow.estimateText(probeJson) > MAX_RESULT_TOKENS && items.size() > 1) {
                    items.remove(items.size() - 1);
                    truncated = true;
                    break;
                }

                externalCitations.add(KnowledgeChunk.builder()
                        .chunkId(n.chunkId())
                        .documentId(n.documentId())
                        .documentTitle(n.documentTitle())
                        .chunkIndex(n.chunkIndex())
                        .chunkType(n.chunkType())
                        .content(n.content())
                        .similarity(0.5)
                        .build());
            }

            if (ragSearchTool != null && !externalCitations.isEmpty()) {
                ragSearchTool.recordExternalChunks(externalCitations);
            }

            return objectMapper.writeValueAsString(Map.of(
                    "documentId", documentId,
                    "centerChunkIndex", chunkIndex,
                    "chunks", items,
                    "total", items.size(),
                    "truncated", truncated
            ));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return toolError(e.getMessage() == null ? "无法读取邻近分块" : e.getMessage());
        } catch (Exception e) {
            return toolError("读取邻近分块失败: " + (e.getMessage() == null ? "未知错误" : e.getMessage()));
        }
    }

    private String toolError(String message) {
        try {
            return objectMapper.writeValueAsString(Map.of("error", message));
        } catch (Exception ignored) {
            return "{\"error\":\"读取邻近分块失败\"}";
        }
    }
}
