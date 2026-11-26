package cn.ray.application.kb.port;

import cn.ray.application.kb.model.VectorSearchResult;

import java.util.List;

/**
 * 文档分块仓储接口
 */
public interface DocumentChunkRepository<T> {
    
    T save(T chunk);
    
    List<T> saveAll(List<T> chunks);
    
    List<T> findByDocumentId(Long documentId);

    /**
     * 按文档 ID、归属用户与分块序号区间查询邻近分块（按 chunk_index 升序，租户隔离）
     */
    default List<T> findByDocumentIdAndChunkIndexBetween(Long documentId, Long userId, int fromIndex, int toIndex) {
        return List.of();
    }
    
    /**
     * 向量相似度检索（全库）
     */
    default List<VectorSearchResult> searchByVector(float[] embedding, Long userId, int topK, double threshold) {
        return searchByVector(embedding, userId, topK, threshold, null);
    }

    /**
     * 向量相似度检索
     *
     * @param embedding  查询向量
     * @param userId     用户ID（租户隔离）
     * @param topK       返回数量
     * @param threshold  相似度阈值
     * @param scopeTags  检索作用域：null/空=全库；否则只取 document.tag ∈ scopeTags
     * @return 相似度大于阈值的分块列表
     */
    List<VectorSearchResult> searchByVector(float[] embedding, Long userId, int topK, double threshold,
                                            java.util.Collection<String> scopeTags);

    default List<VectorSearchResult> searchByVector(float[] embedding, Long userId, int topK, double threshold,
                                                    java.util.Collection<String> scopeTags, Long documentId) {
        List<VectorSearchResult> results = searchByVector(embedding, userId, topK, threshold, scopeTags);
        if (documentId == null || results == null) return results == null ? List.of() : results;
        return results.stream().filter(r -> documentId.equals(r.getDocumentId())).toList();
    }
    
    /**
     * 删除文档的所有分块
     * 
     * @param documentId 文档 ID
     * @return 删除的分块数量
     */
    int deleteByDocumentId(Long documentId);

    /**
     * 统计文档的分块数量
     */
    long countByDocumentId(Long documentId);

    /**
     * 批量统计多个文档的分块数量（文档列表用，替代逐文档 N+1 查询）
     *
     * @return documentId → chunk 数
     */
    java.util.Map<Long, Long> countByDocumentIds(List<Long> documentIds);
}