package cn.ray.domain.knowledge.service.rag;

import cn.ray.domain.knowledge.model.valobj.KnowledgeChunk;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 引用装配器 - 把检索片段装配为「带编号的上下文」+「结构化引用列表」
 *
 * 设计取舍（借鉴 walioffice 的 Artifact 思路）：
 * - 引用是结构化数据（Citation 列表，随 SSE 事件独立下发），
 *   不做文本 [1][2] 标注再解析 —— 前端可直接渲染引用卡片，可持久化、可版本化。
 * - 上下文文本仍带 [n] 编号，供模型在回答中标注引用来源。
 * - F-50 相邻合并：同一文档、chunkIndex 连续的片段合并为一张卡，
 *   消除「相邻雷同卡」；相似度取合并段内最高，内容按序拼接。
 *
 */
public class CitationAssembler {

    /**
     * 引用上下文里每个片段展示的最大字符数（防止 context 过长挤占生成预算）
     */
    private static final int MAX_CITATION_CONTENT_CHARS = 600;

    public AssemblyResult assemble(List<KnowledgeChunk> chunks) {
        List<KnowledgeChunk> merged = mergeAdjacent(chunks);

        List<Citation> citations = new ArrayList<>();
        StringBuilder context = new StringBuilder();

        for (int i = 0; i < merged.size(); i++) {
            KnowledgeChunk chunk = merged.get(i);
            int index = i + 1;
            String content = abbreviate(chunk.getContent());

            citations.add(new Citation(
                    index,
                    chunk.getChunkId(),
                    chunk.getDocumentId(),
                    chunk.getDocumentTitle(),
                    content,
                    round3(chunk.getSimilarity())));

            context.append('[').append(index).append("] ")
                   .append('《').append(chunk.getDocumentTitle() == null ? "未知文档" : chunk.getDocumentTitle()).append("》")
                   .append("（相似度 ").append(round3(chunk.getSimilarity())).append("）\n")
                   .append(chunk.getContent())
                   .append("\n\n");
        }

        return new AssemblyResult(citations, context.toString().trim());
    }

    /**
     * F-50 相邻合并：同文档且 chunkIndex 连续的片段并成一段。
     *
     * <p>规则：
     * <ul>
     *   <li>只合并同一 documentId 且 chunkIndex 连续（+1 递进）的片段；</li>
     *   <li>chunkIndex 缺失（null）的来源不参与合并，原样保留；</li>
     *   <li>合并段取段内最高相似度代表排序权重，chunkId 取段首（前端跳转锚点）；</li>
     *   <li>合并后的片段保持在输入（相似度排序）里首次出现的位置。</li>
     * </ul>
     */
    private List<KnowledgeChunk> mergeAdjacent(List<KnowledgeChunk> chunks) {
        if (chunks == null || chunks.size() <= 1) {
            return chunks;
        }
        // 文档 → 该文档在输入中出现的全部 chunkIndex，用于跨排序位置找相邻段
        Map<Long, Set<Integer>> indexesByDoc = new HashMap<>();
        for (KnowledgeChunk chunk : chunks) {
            if (chunk.getChunkIndex() != null) {
                indexesByDoc.computeIfAbsent(chunk.getDocumentId(), k -> new HashSet<>())
                        .add(chunk.getChunkIndex());
            }
        }

        List<KnowledgeChunk> result = new ArrayList<>(chunks.size());
        Set<Integer> consumed = new HashSet<>();
        for (int i = 0; i < chunks.size(); i++) {
            KnowledgeChunk head = chunks.get(i);
            if (consumed.contains(i) || head.getChunkIndex() == null) {
                if (!consumed.contains(i)) {
                    result.add(head);
                }
                continue;
            }
            List<KnowledgeChunk> run = new ArrayList<>();
            run.add(head);
            int next = head.getChunkIndex() + 1;
            Set<Integer> docIndexes = indexesByDoc.get(head.getDocumentId());
            while (docIndexes != null && docIndexes.contains(next)) {
                KnowledgeChunk follower = takeByIndex(chunks, head.getDocumentId(), next, consumed);
                if (follower == null) {
                    break;
                }
                run.add(follower);
                next++;
            }
            if (run.size() == 1) {
                result.add(head);
                continue;
            }
            run.sort(java.util.Comparator.comparingInt(KnowledgeChunk::getChunkIndex));
            KnowledgeChunk best = run.get(0);
            // 引用中的 similarity 仅表示向量相似度，不能用 BM25 或 RRF 分数覆盖。
            double maxSimilarity = run.stream().mapToDouble(KnowledgeChunk::getSimilarity).max().orElse(0);
            result.add(KnowledgeChunk.builder()
                    .chunkId(best.getChunkId())
                    .documentId(head.getDocumentId())
                    .documentTitle(head.getDocumentTitle())
                    .content(run.stream().map(KnowledgeChunk::getContent)
                            .reduce((a, b) -> a + "\n\n" + b).orElse(""))
                    .similarity(maxSimilarity)
                    .chunkIndex(head.getChunkIndex())
                    .build());
        }
        return result;
    }

    /** 在输入里找「指定文档 + 指定 chunkIndex」的未消费片段并标记消费 */
    private static KnowledgeChunk takeByIndex(List<KnowledgeChunk> chunks, Long documentId,
                                              int chunkIndex, Set<Integer> consumed) {
        for (int i = 0; i < chunks.size(); i++) {
            if (consumed.contains(i)) {
                continue;
            }
            KnowledgeChunk chunk = chunks.get(i);
            if (documentId != null && documentId.equals(chunk.getDocumentId())
                    && chunk.getChunkIndex() != null && chunk.getChunkIndex() == chunkIndex) {
                consumed.add(i);
                return chunk;
            }
        }
        return null;
    }

    private String abbreviate(String text) {
        if (text == null) {
            return "";
        }
        return text.length() <= MAX_CITATION_CONTENT_CHARS
                ? text
                : text.substring(0, MAX_CITATION_CONTENT_CHARS) + "…";
    }

    private double round3(double v) {
        return Math.round(v * 1000) / 1000.0;
    }

    /**
     * 单条引用：回答中的 [n] 对应这里
     */
    public record Citation(int index, Long chunkId, Long documentId,
                           String documentTitle, String content, double similarity) {
    }

    public record AssemblyResult(List<Citation> citations, String contextText) {
    }
}
