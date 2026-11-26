package cn.ray.runtime.infrastructure.adapter.repository.document;

import cn.ray.application.kb.model.DocumentEntity;
import cn.ray.application.kb.port.DocumentRepository;
import cn.ray.domain.types.enums.DocumentStatus;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * 文档仓储适配器 - JdbcTemplate 实现
 */
@Repository
@RequiredArgsConstructor
public class DocumentRepositoryAdapter implements DocumentRepository<DocumentEntity> {

    private final JdbcTemplate jdbcTemplate;

    private static final RowMapper<DocumentEntity> MAPPER = (rs, rowNum) -> DocumentEntity.builder()
            .id(rs.getLong("id"))
            .userId(rs.getLong("user_id"))
            .title(rs.getString("title"))
            .fileName(rs.getString("file_name"))
            .tag(rs.getString("tag"))
            .status(rs.getString("status"))
            .processingStartedAt(rs.getTimestamp("processing_started_at") == null
                    ? null : rs.getTimestamp("processing_started_at").toLocalDateTime())
            .processingFinishedAt(rs.getTimestamp("processing_finished_at") == null
                    ? null : rs.getTimestamp("processing_finished_at").toLocalDateTime())
            .errorMessage(rs.getString("error_message"))
            .isDeleted(rs.getBoolean("is_deleted"))
            // RAG V2 分层存储字段：full_text 可能很大，仅按需读取的查询才会用到
            .fullText(rs.getString("full_text"))
            .wordCount((Integer) rs.getObject("word_count"))
            .charCount((Integer) rs.getObject("char_count"))
            .docWeight(rs.getObject("doc_weight") == null ? null : rs.getDouble("doc_weight"))
            .docType(rs.getString("doc_type"))
            .createdAt(rs.getTimestamp("created_at") == null ? null : rs.getTimestamp("created_at").toLocalDateTime())
            .updatedAt(rs.getTimestamp("updated_at") == null ? null : rs.getTimestamp("updated_at").toLocalDateTime())
            .build();

    @Override
    public DocumentEntity save(DocumentEntity document) {
        if (document.getId() == null) {
            // storage_key 列为历史遗留（原文存分块拼接，不落盘文件），新代码不再写入
            String sql = """
                INSERT INTO document (user_id, title, file_name, tag, status,
                                      processing_started_at, processing_finished_at, error_message, is_deleted,
                                      full_text, word_count, char_count, doc_weight, doc_type)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, FALSE, ?, ?, ?, ?, ?) RETURNING id
                """;
            Long id = jdbcTemplate.queryForObject(sql, Long.class,
                    document.getUserId(),
                    document.getTitle(),
                    document.getFileName(),
                    document.getTag(),
                    document.getStatus() == null ? "PENDING" : document.getStatus(),
                    document.getProcessingStartedAt(),
                    document.getProcessingFinishedAt(),
                    document.getErrorMessage(),
                    document.getFullText(),
                    document.getWordCount() == null ? 0 : document.getWordCount(),
                    document.getCharCount() == null ? 0 : document.getCharCount(),
                    document.getDocWeight() == null ? 1.0 : document.getDocWeight(),
                    document.getDocType() == null ? "PLAIN_TEXT" : document.getDocType());
            document.setId(id);
        } else {
            jdbcTemplate.update(
                    "UPDATE document SET title = ?, file_name = ?, tag = ?, status = ?, "
                            + "processing_started_at = ?, processing_finished_at = ?, error_message = ?, "
                            + "full_text = ?, word_count = ?, char_count = ?, doc_weight = ?, doc_type = ?, "
                            + "updated_at = CURRENT_TIMESTAMP WHERE id = ?",
                    document.getTitle(), document.getFileName(), document.getTag(),
                    document.getStatus(), document.getProcessingStartedAt(),
                    document.getProcessingFinishedAt(), document.getErrorMessage(),
                    document.getFullText(),
                    document.getWordCount() == null ? 0 : document.getWordCount(),
                    document.getCharCount() == null ? 0 : document.getCharCount(),
                    document.getDocWeight() == null ? 1.0 : document.getDocWeight(),
                    document.getDocType() == null ? "PLAIN_TEXT" : document.getDocType(),
                    document.getId());
        }
        return document;
    }

    @Override
    public Optional<DocumentEntity> findById(Long id) {
        List<DocumentEntity> list = jdbcTemplate.query(
                "SELECT * FROM document WHERE id = ? AND is_deleted = FALSE", MAPPER, id);
        return list.stream().findFirst();
    }

    @Override
    public Optional<DocumentEntity> findByIdIncludingDeleted(Long id) {
        List<DocumentEntity> list = jdbcTemplate.query(
                "SELECT * FROM document WHERE id = ?", MAPPER, id);
        return list.stream().findFirst();
    }

    @Override
    public Optional<DocumentEntity> findByIdIncludeDeleted(Long id) {
        return findByIdIncludingDeleted(id);
    }

    @Override
    public Optional<DocumentEntity> findByIdForUpdate(Long id) {
        return jdbcTemplate.query("SELECT * FROM document WHERE id = ? AND is_deleted = FALSE FOR UPDATE",
                MAPPER, id).stream().findFirst();
    }

    @Override
    public Optional<DocumentEntity> findByIdForUpdateIncludingDeleted(Long id) {
        return jdbcTemplate.query("SELECT * FROM document WHERE id = ? FOR UPDATE",
                MAPPER, id).stream().findFirst();
    }

    @Override
    public boolean updateTag(Long id, Long userId, String tag) {
        return jdbcTemplate.update("UPDATE document SET tag = ?, updated_at = CURRENT_TIMESTAMP "
                + "WHERE id = ? AND user_id = ? AND is_deleted = FALSE", tag, id, userId) == 1;
    }

    @Override
    public boolean updateMeta(Long id, Long userId, String title, Double docWeight) {
        return jdbcTemplate.update(
                "UPDATE document SET title = COALESCE(?, title), doc_weight = COALESCE(?, doc_weight), "
                        + "updated_at = CURRENT_TIMESTAMP WHERE id = ? AND user_id = ? AND is_deleted = FALSE",
                title, docWeight, id, userId) == 1;
    }

    @Override
    public List<DocumentEntity> findByUserId(Long userId) {
        return jdbcTemplate.query(
                "SELECT * FROM document WHERE user_id = ? AND is_deleted = FALSE ORDER BY created_at DESC",
                MAPPER, userId);
    }

    @Override
    public void deleteById(Long id) {
        jdbcTemplate.update("UPDATE document SET is_deleted = TRUE, updated_at = CURRENT_TIMESTAMP WHERE id = ?", id);
    }

    @Override
    public boolean existsById(Long id) {
        Boolean exists = jdbcTemplate.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM document WHERE id = ? AND is_deleted = FALSE)", Boolean.class, id);
        return Boolean.TRUE.equals(exists);
    }

    @Override
    public long countByUserIdAndStatusNot(Long userId, DocumentStatus status) {
        String sql = """
            SELECT COUNT(*) FROM document 
            WHERE user_id = ? 
              AND status != ? 
              AND is_deleted = FALSE
            """;
        Number result = jdbcTemplate.queryForObject(sql, Number.class, userId, status.getCode());
        return result != null ? result.longValue() : 0;
    }

    @Override
    public Optional<DocumentEntity> findByUserIdAndTitle(Long userId, String title) {
        List<DocumentEntity> list = jdbcTemplate.query(
                "SELECT * FROM document WHERE user_id = ? AND title = ? AND is_deleted = FALSE",
                MAPPER, userId, title);
        return list.stream().findFirst();
    }

    /**
     * 排序字段白名单：sortBy 来自前端查询参数，直接拼接会有注入风险
     */
    private static String sortColumn(String sortBy) {
        return "title".equalsIgnoreCase(sortBy) ? "title" : "created_at";
    }

    /** 关键词模糊匹配：转义 % _ \，避免通配符注入拖垮全表扫描 */
    private static String likePattern(String keyword) {
        if (keyword == null || keyword.isBlank()) {
            return null;
        }
        String escaped = keyword.trim()
                .replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
        return "%" + escaped + "%";
    }

    private static final String SUMMARY_COLUMNS =
            "id, user_id, title, file_name, tag, status, processing_started_at, processing_finished_at, "
                    + "error_message, is_deleted, NULL AS full_text, word_count, char_count, doc_weight, "
                    + "doc_type, created_at, updated_at";

    @Override
    public List<DocumentEntity> findPageByUserId(Long userId, String keyword, String sortBy,
                                                 String order, int offset, int limit) {
        String pattern = likePattern(keyword);
        String sortCol = sortColumn(sortBy);
        String orderDir = "asc".equalsIgnoreCase(order) ? "ASC" : "DESC";
        String sql;
        Object[] args;
        if (pattern != null) {
            sql = "SELECT " + SUMMARY_COLUMNS + " FROM document WHERE user_id = ? AND is_deleted = FALSE AND title ILIKE ? "
                    + "ORDER BY " + sortCol + " " + orderDir + ", id " + orderDir + " LIMIT ? OFFSET ?";
            args = new Object[]{userId, pattern, limit, offset};
        } else {
            sql = "SELECT " + SUMMARY_COLUMNS + " FROM document WHERE user_id = ? AND is_deleted = FALSE "
                    + "ORDER BY " + sortCol + " " + orderDir + ", id " + orderDir + " LIMIT ? OFFSET ?";
            args = new Object[]{userId, limit, offset};
        }
        return jdbcTemplate.query(sql, MAPPER, args);
    }

    @Override
    public long countByUserId(Long userId, String keyword) {
        String pattern = likePattern(keyword);
        String sql = "SELECT COUNT(*) FROM document WHERE user_id = ? AND is_deleted = FALSE";
        if (pattern != null) {
            sql += " AND title ILIKE ?";
            Number result = jdbcTemplate.queryForObject(sql, Number.class, userId, pattern);
            return result == null ? 0 : result.longValue();
        }
        Number result = jdbcTemplate.queryForObject(sql, Number.class, userId);
        return result == null ? 0 : result.longValue();
    }

    @Override
    public void restoreById(Long id) {
        jdbcTemplate.update(
                "UPDATE document SET is_deleted = FALSE, updated_at = CURRENT_TIMESTAMP WHERE id = ?",
                id);
    }
}
