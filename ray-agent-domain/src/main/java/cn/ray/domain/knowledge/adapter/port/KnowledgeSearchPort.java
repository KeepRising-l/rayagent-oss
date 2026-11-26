package cn.ray.domain.knowledge.adapter.port;

import cn.ray.domain.knowledge.model.valobj.KnowledgeChunk;

import java.util.List;

/**
 * 知识检索端口 - 向量相似度检索的领域抽象
 *
 * 定义在 domain，实现在 infrastructure（由 infrastructure 的
 * EmbeddingPort + DocumentChunkRepository 组合完成）。
 * domain 层不关心向量化与 SQL 细节。
 *
 * topK 与 minScore 由调用方传入，端口本身不持有检索策略。
 */
public interface KnowledgeSearchPort {

    /**
     * 按查询文本检索知识库（全库，不限作用域）
     */
    default List<KnowledgeChunk> search(String query, int topK, double minScore, Long userId) {
        return search(query, topK, minScore, userId, null);
    }

    /**
     * 按查询文本检索知识库
     *
     * @param query      用户问题或独立检索文本
     * @param topK       返回条数
     * @param minScore   相似度阈值，低于该值的片段不返回；传 0 或负数表示不过滤
     * @param userId     用户 ID（租户隔离）
     * @param scopeTags  检索作用域：null/空 = 全库；否则只在文档 tag ∈ 该集合内检索（F-47 只收窄）
     * @return 相似度从高到低排序的命中片段
     */
    List<KnowledgeChunk> search(String query, int topK, double minScore, Long userId,
                                java.util.Collection<String> scopeTags);

    default List<KnowledgeChunk> search(String query, int topK, double minScore, Long userId,
                                        java.util.Collection<String> scopeTags, Long documentId) {
        List<KnowledgeChunk> results = search(query, topK, minScore, userId, scopeTags);
        if (documentId == null || results == null) return results == null ? List.of() : results;
        return results.stream().filter(chunk -> documentId.equals(chunk.getDocumentId())).toList();
    }
}
