package cn.ray.domain.knowledge.adapter.port;

import cn.ray.domain.knowledge.model.valobj.KnowledgeChunk;

import java.util.List;

/**
 * 检索分块多维重排序端口（RAG V2）
 */
@FunctionalInterface
public interface ChunkRerankPort {

    /**
     * 对混合检索召回并经 RRF 融合后的候选分块做多维重排序，截取前 topK 条。
     *
     * @param chunks RRF 融合候选集
     * @param query  用户查询文本
     * @param topK   最终保留分块数
     * @return 重排序后的 Top-K 分块
     */
    List<KnowledgeChunk> rerank(List<KnowledgeChunk> chunks, String query, int topK);
}
