package cn.ray.domain.knowledge.adapter.port;

import cn.ray.domain.knowledge.model.valobj.KnowledgeChunk;

import java.util.Collection;
import java.util.List;

/**
 * 关键词检索端口（BM25） - 与 {@link KnowledgeSearchPort}（语义检索）并列的第二路召回
 *
 * <p>语义检索擅长理解意图，但对专有名词、章节号、代码标识符不敏感；
 * BM25 基于词项精确匹配，正好补上这块。两路结果由上层用 RRF 融合。
 *
 * <p>定义在 domain，实现在 infrastructure（bm25_index / document_stats 两张表）。
 */
public interface KeywordSearchPort {

    /**
     * 按查询文本做 BM25 关键词检索
     *
     * @param query     查询文本
     * @param topK      返回条数
     * @param userId    用户 ID（租户隔离）
     * @param scopeTags 检索作用域：null/空 = 全库；否则只取 document.tag ∈ scopeTags
     * @return 按 BM25 分数从高到低的命中片段（similarity 字段填 BM25 归一化分数）
     */
    List<KnowledgeChunk> search(String query, int topK, Long userId, Collection<String> scopeTags);

    default List<KnowledgeChunk> search(String query, int topK, Long userId,
                                        Collection<String> scopeTags, Long documentId) {
        List<KnowledgeChunk> results = search(query, topK, userId, scopeTags);
        if (documentId == null || results == null) return results == null ? List.of() : results;
        return results.stream().filter(chunk -> documentId.equals(chunk.getDocumentId())).toList();
    }
}
