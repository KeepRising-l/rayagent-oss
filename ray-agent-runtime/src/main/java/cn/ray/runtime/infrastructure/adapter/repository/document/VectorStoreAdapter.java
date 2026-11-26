package cn.ray.runtime.infrastructure.adapter.repository.document;

import cn.ray.application.kb.model.DocumentChunkEntity;
import cn.ray.application.kb.port.DocumentChunkRepository;
import cn.ray.application.kb.model.VectorSearchResult;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * 向量存储适配器 - 使用 PostgreSQL pgvector
 */
@Repository
@RequiredArgsConstructor
public class VectorStoreAdapter implements DocumentChunkRepository<DocumentChunkEntity> {

    private final JdbcTemplate jdbcTemplate;
    @org.springframework.beans.factory.annotation.Value("${embedding.model:BAAI/bge-m3}@${embedding.revision:1}")
    private String embeddingModel;
    @org.springframework.beans.factory.annotation.Value("${embedding.revision:1}")
    private String embeddingRevision = "1";
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private cn.ray.application.admin.service.SystemConfigService systemConfigService;

    private String resolveEmbeddingModelTag() {
        if (systemConfigService != null) {
            String configured = systemConfigService.getEmbeddingModel();
            if (configured != null && !configured.isBlank()) {
                return configured.trim() + "@" + (embeddingRevision == null || embeddingRevision.isBlank() ? "1" : embeddingRevision);
            }
        }
        return embeddingModel;
    }

    @Override
    public DocumentChunkEntity save(DocumentChunkEntity chunk) {
        if (chunk.getId() == null) {
            String modelTag = resolveEmbeddingModelTag();
            String sql = "INSERT INTO document_chunk (document_id, user_id, content, embedding, chunk_index, "
                    + "start_offset, end_offset, chunk_type, metadata, embedding_model) "
                    + "VALUES (?, ?, ?, ?::vector, ?, ?, ?, ?, ?::jsonb, ?) RETURNING id";
            Long id = jdbcTemplate.queryForObject(sql, Long.class,
                    chunk.getDocumentId(),
                    chunk.getUserId(),
                    chunk.getContent(),
                    toVectorString(chunk.getEmbedding()),
                    chunk.getChunkIndex(),
                    startOffsetOf(chunk),
                    endOffsetOf(chunk),
                    chunkTypeOf(chunk),
                    chunk.getMetadata(), modelTag);
            chunk.setId(id);
        }
        return chunk;
    }

    @Override
    public List<DocumentChunkEntity> saveAll(List<DocumentChunkEntity> chunks) {
        if (chunks == null || chunks.isEmpty()) {
            return chunks;
        }
        String modelTag = resolveEmbeddingModelTag();
        // JDBC 批量插入：旧实现逐条 save（每块一次 DB 往返），长文档入库可达数百上千次往返
        String sql = "INSERT INTO document_chunk (document_id, user_id, content, embedding, chunk_index, "
                + "start_offset, end_offset, chunk_type, metadata, embedding_model) "
                + "VALUES (?, ?, ?, ?::vector, ?, ?, ?, ?, ?::jsonb, ?)";
        jdbcTemplate.batchUpdate(sql, chunks, 500, (ps, chunk) -> {
            ps.setLong(1, chunk.getDocumentId());
            ps.setLong(2, chunk.getUserId());
            ps.setString(3, chunk.getContent());
            ps.setString(4, toVectorString(chunk.getEmbedding()));
            ps.setInt(5, chunk.getChunkIndex());
            ps.setInt(6, startOffsetOf(chunk));
            ps.setInt(7, endOffsetOf(chunk));
            ps.setString(8, chunkTypeOf(chunk));
            ps.setString(9, chunk.getMetadata());
            ps.setString(10, modelTag);
        });
        return chunks;
    }

    /** 位置/类型字段缺省值：老调用方（如知识写回）不填这些字段时保持与建表默认值一致 */
    private static int startOffsetOf(DocumentChunkEntity chunk) {
        return chunk.getStartOffset() == null ? 0 : chunk.getStartOffset();
    }

    private static int endOffsetOf(DocumentChunkEntity chunk) {
        return chunk.getEndOffset() == null ? 0 : chunk.getEndOffset();
    }

    private static String chunkTypeOf(DocumentChunkEntity chunk) {
        return chunk.getChunkType() == null || chunk.getChunkType().isBlank()
                ? "paragraph" : chunk.getChunkType();
    }

    @Override
    public List<DocumentChunkEntity> findByDocumentId(Long documentId) {
        String sql = "SELECT id, document_id, user_id, content, chunk_index, "
                + "start_offset, end_offset, chunk_type, metadata "
                + "FROM document_chunk WHERE document_id = ?";
        return jdbcTemplate.query(sql, CHUNK_ENTITY_MAPPER, documentId);
    }

    @Override
    public List<DocumentChunkEntity> findByDocumentIdAndChunkIndexBetween(Long documentId, Long userId, int fromIndex, int toIndex) {
        String sql = "SELECT id, document_id, user_id, content, chunk_index, "
                + "start_offset, end_offset, chunk_type, metadata "
                + "FROM document_chunk WHERE document_id = ? AND user_id = ? AND chunk_index BETWEEN ? AND ? "
                + "ORDER BY chunk_index ASC";
        return jdbcTemplate.query(sql, CHUNK_ENTITY_MAPPER, documentId, userId, fromIndex, toIndex);
    }

    private static final org.springframework.jdbc.core.RowMapper<DocumentChunkEntity> CHUNK_ENTITY_MAPPER =
            (rs, rowNum) -> DocumentChunkEntity.builder()
                    .id(rs.getLong("id"))
                    .documentId(rs.getLong("document_id"))
                    .userId(rs.getLong("user_id"))
                    .content(rs.getString("content"))
                    .chunkIndex(rs.getInt("chunk_index"))
                    .startOffset((Integer) rs.getObject("start_offset"))
                    .endOffset((Integer) rs.getObject("end_offset"))
                    .chunkType(rs.getString("chunk_type"))
                    .metadata(rs.getString("metadata"))
                    .build();

    @Override
    public List<VectorSearchResult> searchByVector(float[] embedding, Long userId, int topK, double threshold,
                                                   java.util.Collection<String> scopeTags) {
        return searchByVector(embedding, userId, topK, threshold, scopeTags, null);
    }

    @Override
    public List<VectorSearchResult> searchByVector(float[] embedding, Long userId, int topK, double threshold,
                                                   java.util.Collection<String> scopeTags, Long documentId) {
        // 作用域过滤：scopeTags 为空 → 全库；否则 AND d.tag IN (?,?,...)
        // 用 IN + 占位符，避免 JDBC 对 text[] 字面量绑定的兼容问题
        boolean hasScope = scopeTags != null && !scopeTags.isEmpty();
        List<String> tagList = hasScope ? List.copyOf(scopeTags) : List.of();
        String scopeClause = "";
        if (hasScope) {
            String placeholders = String.join(",", java.util.Collections.nCopies(tagList.size(), "?"));
            scopeClause = " AND d.tag IN (" + placeholders + ")";
        }
        String docClause = documentId != null ? " AND dc.document_id = ?" : "";
        String sql = """
            SELECT dc.id as chunk_id, dc.document_id, d.title as document_title,
                   dc.content, dc.chunk_index, 1 - (dc.embedding <=> ?::vector) as similarity
            FROM document_chunk dc
            JOIN document d ON dc.document_id = d.id
            WHERE dc.user_id = ?
              AND d.is_deleted = false
              AND d.status = 'READY'
              AND 1 - (dc.embedding <=> ?::vector) >= ?
            """ + scopeClause + docClause + """
            ORDER BY dc.embedding <=> ?::vector
            LIMIT ?
            """;
        String vectorStr = toVectorString(embedding);
        var mapper = (org.springframework.jdbc.core.RowMapper<VectorSearchResult>) (rs, rowNum) -> VectorSearchResult.builder()
                .chunkId(rs.getLong("chunk_id"))
                .documentId(rs.getLong("document_id"))
                .documentTitle(rs.getString("document_title"))
                .content(rs.getString("content"))
                .chunkIndex((Integer) rs.getObject("chunk_index"))
                .similarity(rs.getDouble("similarity"))
                .build();

        if (hasScope || documentId != null) {
            List<Object> args = new java.util.ArrayList<>(7 + tagList.size());
            args.add(vectorStr);
            args.add(userId);
            args.add(vectorStr);
            args.add(threshold);
            args.addAll(tagList);
            if (documentId != null) {
                args.add(documentId);
            }
            args.add(vectorStr);
            args.add(topK);
            return jdbcTemplate.query(sql, mapper, args.toArray());
        }
        return jdbcTemplate.query(sql, mapper, vectorStr, userId, vectorStr, threshold, vectorStr, topK);
    }

    @Override
    public int deleteByDocumentId(Long documentId) {
        return jdbcTemplate.update("DELETE FROM document_chunk WHERE document_id = ?", documentId);
    }

    @Override
    public long countByDocumentId(Long documentId) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM document_chunk WHERE document_id = ?", Long.class, documentId);
        return count == null ? 0 : count;
    }

    @Override
    public java.util.Map<Long, Long> countByDocumentIds(List<Long> documentIds) {
        if (documentIds == null || documentIds.isEmpty()) {
            return java.util.Map.of();
        }
        String placeholders = String.join(",", java.util.Collections.nCopies(documentIds.size(), "?"));
        String sql = "SELECT document_id, COUNT(*) FROM document_chunk WHERE document_id IN ("
                + placeholders + ") GROUP BY document_id";
        java.util.Map<Long, Long> result = new java.util.HashMap<>();
        jdbcTemplate.query(sql, rs -> {
            result.put(rs.getLong("document_id"), rs.getLong("count"));
        }, documentIds.toArray());
        return result;
    }

    /**
     * 将 float[] 转换为 pgvector 格式的字符串
     */
    private String toVectorString(float[] embedding) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < embedding.length; i++) {
            if (i > 0) {
                sb.append(",");
            }
            sb.append(embedding[i]);
        }
        sb.append("]");
        return sb.toString();
    }
}
