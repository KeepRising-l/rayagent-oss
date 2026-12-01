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
}
