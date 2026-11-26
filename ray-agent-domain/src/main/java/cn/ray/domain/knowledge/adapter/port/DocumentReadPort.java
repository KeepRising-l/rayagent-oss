package cn.ray.domain.knowledge.adapter.port;

import java.util.Collection;
import java.util.List;

/**
 * 文档读取端口 - 面试等场景读取用户知识库文档全文，及多跳 RAG 邻近分块精读
 */
public interface DocumentReadPort {

    /**
     * @param documentId 文档 ID
     * @param userId     归属用户（租户隔离）
     * @return 文档元信息 + 全文；不存在、非本人或未就绪时抛异常
     */
    DocumentContent read(Long documentId, Long userId);

    /**
     * 读取指定文档某个分块前后 window 个邻近分块（租户与作用域双隔离）。
     */
    default List<ChunkNeighbor> readNeighbors(Long documentId, Long userId, int centerChunkIndex,
                                              int window, Collection<String> scopeTags) {
        return List.of();
    }

    /**
     * @param content 全文。优先取 document.full_text（RAG V2 入库时落库的完整原文），
     *                旧数据回退为按 chunk_index 拼接的分块内容
     */
    record DocumentContent(Long documentId, String title, String content) {}

    record ChunkNeighbor(Long chunkId, Long documentId, String documentTitle,
                         int chunkIndex, String content, String chunkType) {}
}
