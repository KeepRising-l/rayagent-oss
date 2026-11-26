package cn.ray.runtime.infrastructure.adapter.repository.interview;

import cn.ray.application.interview.model.InterviewEntity;
import cn.ray.application.interview.port.InterviewRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * 面试仓储适配器
 */
@Repository
@RequiredArgsConstructor
public class InterviewRepositoryAdapter implements InterviewRepository {

    private final JdbcTemplate jdbcTemplate;

    private static final RowMapper<InterviewEntity> MAPPER = (rs, rowNum) -> InterviewEntity.builder()
            .id(rs.getLong("id"))
            .userId(rs.getLong("user_id"))
            .sessionId(rs.getObject("session_id") == null ? null : rs.getLong("session_id"))
            .documentId(rs.getObject("document_id") == null ? null : rs.getLong("document_id"))
            .documentTitle(rs.getString("document_title"))
            .status(rs.getString("status"))
            .report(rs.getString("report"))
            .reportStatus(rs.getString("report_status"))
            .createdAt(rs.getTimestamp("created_at") == null ? null : rs.getTimestamp("created_at").toLocalDateTime())
            .finishedAt(rs.getTimestamp("finished_at") == null ? null : rs.getTimestamp("finished_at").toLocalDateTime())
            .build();

    @Override
    public InterviewEntity save(InterviewEntity e) {
        if (e.getId() == null) {
            String sql = """
                INSERT INTO interview (user_id, session_id, document_id, document_title, status, report, report_status)
                VALUES (?, ?, ?, ?, ?, ?, ?) RETURNING id
                """;
            Long id = jdbcTemplate.queryForObject(sql, Long.class,
                    e.getUserId(), e.getSessionId(), e.getDocumentId(), e.getDocumentTitle(),
                    e.getStatus(), e.getReport(), e.getReportStatus());
            e.setId(id);
        } else {
            jdbcTemplate.update("""
                UPDATE interview SET status = ?, report = ?, report_status = ?, finished_at = ?
                WHERE id = ?
                """, e.getStatus(), e.getReport(), e.getReportStatus(), e.getFinishedAt(), e.getId());
        }
        return e;
    }

    @Override
    public Optional<InterviewEntity> findById(Long id) {
        return jdbcTemplate.query("SELECT * FROM interview WHERE id = ?", MAPPER, id)
                .stream().findFirst();
    }

    @Override
    public List<InterviewEntity> findByUserId(Long userId) {
        return jdbcTemplate.query(
                "SELECT * FROM interview WHERE user_id = ? ORDER BY created_at DESC", MAPPER, userId);
    }

    @Override
    public Optional<InterviewEntity> findInProgressByUserId(Long userId) {
        return jdbcTemplate.query(
                "SELECT * FROM interview WHERE user_id = ? AND status = 'IN_PROGRESS' ORDER BY id DESC LIMIT 1",
                MAPPER, userId).stream().findFirst();
    }

    @Override
    public boolean deleteByIdAndUserId(Long id, Long userId) {
        return jdbcTemplate.update("DELETE FROM interview WHERE id = ? AND user_id = ?", id, userId) == 1;
    }
}
