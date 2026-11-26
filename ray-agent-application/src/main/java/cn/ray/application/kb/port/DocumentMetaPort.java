package cn.ray.application.kb.port;

import cn.ray.domain.knowledge.model.valobj.KnowledgeChunk;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.Map;

/**
 * 文档元数据读取端口 - 供重排序使用
 *
 * <p>重排序需要「文档权重」和「文档新鲜度」两个维度，但它们不在
 * {@link cn.ray.domain.knowledge.model.valobj.KnowledgeChunk} 上（chunk 只关心内容与相似度）。
 * 通过本端口批量补齐，避免逐条查询（N+1）。
 */
public interface DocumentMetaPort {

    /**
     * @param documentId  文档 ID
     * @param weight      文档权重（1.0~2.0，用户标记的重要文档更高）
     * @param updatedAt   最近更新时间，用于计算新鲜度
     * @param totalChunks 文档总分块数，用于精确计算段落相对位置得分
     */
    record DocumentMeta(Long documentId, double weight, LocalDateTime updatedAt, int totalChunks) {
        public DocumentMeta(Long documentId, double weight, LocalDateTime updatedAt) {
            this(documentId, weight, updatedAt, 0);
        }
    }

    /**
     * 批量加载文档元数据
     *
     * @param documentIds 文档 ID 集合
     * @return documentId → 元数据；查不到的 ID 不在结果里，调用方按默认值处理
     */
    Map<Long, DocumentMeta> loadAll(Collection<Long> documentIds);
}
