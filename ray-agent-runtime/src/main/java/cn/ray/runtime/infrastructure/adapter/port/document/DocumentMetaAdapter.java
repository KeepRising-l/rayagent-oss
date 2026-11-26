package cn.ray.runtime.infrastructure.adapter.port.document;

import cn.ray.application.kb.port.DocumentMetaPort;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * 文档元数据适配器 - 为重排序提供 doc_weight 与 updated_at
 *
 * <p>批量 IN 查询，避免重排序阶段对每个文档各发一条 SQL。
 */
@Repository
@RequiredArgsConstructor
public class DocumentMetaAdapter implements DocumentMetaPort {

    private final JdbcTemplate jdbcTemplate;

    @Override
    public Map<Long, DocumentMeta> loadAll(Collection<Long> documentIds) {
        if (documentIds == null || documentIds.isEmpty()) {
            return Map.of();
        }
        java.util.List<Long> ids = documentIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            return Map.of();
        }
        String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
        String sql = "SELECT d.id, COALESCE(d.doc_weight, 1.0) AS doc_weight, d.updated_at, "
                + "(SELECT COUNT(*) FROM document_chunk dc WHERE dc.document_id = d.id) AS total_chunks "
                + "FROM document d WHERE d.id IN (" + placeholders + ")";
        Map<Long, DocumentMeta> result = new HashMap<>();
        jdbcTemplate.query(sql, rs -> {
            long id = rs.getLong("id");
            double weight = rs.getDouble("doc_weight");
            LocalDateTime updatedAt = rs.getTimestamp("updated_at") == null
                    ? null : rs.getTimestamp("updated_at").toLocalDateTime();
            int totalChunks = rs.getInt("total_chunks");
            result.put(id, new DocumentMeta(id, weight, updatedAt, totalChunks));
        }, ids.toArray());
        return result;
    }
}
