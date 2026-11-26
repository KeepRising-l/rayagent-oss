package cn.ray.application.kb.port;

/**
 * 关键词索引端口 - 文档入库后重建 BM25 倒排索引
 *
 * <p>定义在 application，实现在 infrastructure（bm25_index / document_stats 表）。
 * application 层只关心「入库完成后要把关键词索引刷新一下」，不关心用什么算法、落在哪张表。
 */
public interface KeywordIndexPort {

    /**
     * 重建某文档的关键词索引（幂等）
     *
     * @return 写入的倒排项数量
     */
    int rebuild(Long documentId, Long userId);

    /**
     * 删除某文档的关键词索引（文档删除/覆盖前调用）
     */
    void deleteByDocumentId(Long documentId);
}
