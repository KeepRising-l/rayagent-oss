package cn.ray.agent.mapper;

import cn.ray.agent.entity.DocumentChunkEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

@Mapper
public interface DocumentChunkMapper {

    int deleteByDocumentId(@Param("documentId") Long documentId);

    int batchInsertChunks(@Param("chunks") List<DocumentChunkEntity> chunks);

    List<DocumentChunkEntity> listByDocumentId(@Param("documentId") Long documentId);

    long countByDocumentId(@Param("documentId") Long documentId);

    /**
     * pgvector 余弦相似度检索：1 - (embedding <=> queryVector) 即余弦相似度（范围 [-1, 1]）。
     */
    List<DocumentChunkEntity> searchByVector(@Param("queryVector") String queryVector,
                                             @Param("userId") Long userId,
                                             @Param("topK") int topK,
                                             @Param("minScore") double minScore,
                                             @Param("scopeTags") Collection<String> scopeTags);

    record DocMetaRow(Long documentId, Double docWeight, LocalDateTime updatedAt, Integer totalChunks) {}

    List<DocMetaRow> findDocMetas(@Param("documentIds") Collection<Long> documentIds);

    /**
     * 转为 PostgreSQL pgvector 字面量字符串（如 "[0.123,-0.456,...]"），
     * 配合 MyBatis XML 中的 CAST(#{embeddingText} AS vector) 直接入库与向量检索，零自定义 TypeHandler。
     */
    static String toVectorLiteral(float[] vector) {
        if (vector == null || vector.length == 0) {
            return null;
        }
        StringBuilder sb = new StringBuilder(vector.length * 10 + 2);
        sb.append('[');
        for (int i = 0; i < vector.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(vector[i]);
        }
        sb.append(']');
        return sb.toString();
    }
}
