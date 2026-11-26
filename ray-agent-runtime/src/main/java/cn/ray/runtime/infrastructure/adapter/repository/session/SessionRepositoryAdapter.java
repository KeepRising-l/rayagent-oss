package cn.ray.runtime.infrastructure.adapter.repository.session;

import cn.ray.application.session.model.SessionEntity;
import cn.ray.application.session.port.SessionRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * 会话仓储适配器 - JdbcTemplate 实现
 */
@Repository
@RequiredArgsConstructor
public class SessionRepositoryAdapter implements SessionRepository {

    private final JdbcTemplate jdbcTemplate;

    // RowMapper：一行 ResultSet → SessionEntity（可复用的映射函数）
    private static final RowMapper<SessionEntity> MAPPER = (rs, rowNum) -> SessionEntity.builder()
            .id(rs.getLong("id"))
            .userId(rs.getLong("user_id"))
            .mode(rs.getString("mode"))
            .title(rs.getString("title"))
            .scopeTag(rs.getString("scope_tag"))
            .status(rs.getString("status"))
            .applicationType(rs.getString("application_type"))
            .createdAt(rs.getTimestamp("created_at") == null ? null : rs.getTimestamp("created_at").toLocalDateTime())
            .updatedAt(rs.getTimestamp("updated_at") == null ? null : rs.getTimestamp("updated_at").toLocalDateTime())
            .build();

    @Override
    public SessionEntity save(SessionEntity session) {
        if (session.getId() == null) {
            String sql = """
                INSERT INTO chat_session (user_id, mode, title, scope_tag, status, application_type)
                VALUES (?, ?, ?, ?, ?, ?) RETURNING id
                """;
            Long id = jdbcTemplate.queryForObject(sql, Long.class,
                    session.getUserId(),
                    session.getMode(),
                    session.getTitle(),
                    session.getScopeTag(),
                    session.getStatus() == null ? "ACTIVE" : session.getStatus(),
                    session.getApplicationType() == null ? "chat" : session.getApplicationType());
            session.setId(id);
        } else {
            // 只更新 title：ensureTitle 走的就是这里，写别的列会把建会话时的作用域/场景覆盖掉
            jdbcTemplate.update(
                    "UPDATE chat_session SET title = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ?",
                    session.getTitle(), session.getId());
        }
        return session;
    }

    @Override
    public Optional<SessionEntity> findById(Long id) {
        List<SessionEntity> list = jdbcTemplate.query(
                "SELECT * FROM chat_session WHERE id = ?", MAPPER, id);
        return list.stream().findFirst();
    }

    @Override
    public List<SessionEntity> findByUserId(Long userId) {
        return jdbcTemplate.query(
                """
                SELECT * FROM chat_session
                WHERE user_id = ? AND status <> 'DELETED'
                ORDER BY updated_at DESC
                """,
                MAPPER, userId);
    }

    @Override
    public List<SessionEntity> findByUserIdAndMode(Long userId, String mode) {
        return jdbcTemplate.query(
                """
                SELECT * FROM chat_session
                WHERE user_id = ? AND mode = ? AND status <> 'DELETED'
                ORDER BY updated_at DESC
                """,
                MAPPER, userId, mode);
    }

    @Override
    public void updateApplicationType(Long id, String applicationType) {
        jdbcTemplate.update(
                "UPDATE chat_session SET application_type = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ?",
                applicationType, id);
    }

    @Override
    public void softDelete(Long id) {
        jdbcTemplate.update(
                "UPDATE chat_session SET status = 'DELETED', updated_at = CURRENT_TIMESTAMP WHERE id = ?", id);
    }

    @Override
    public void archive(Long id) {
        jdbcTemplate.update(
                "UPDATE chat_session SET status = 'ARCHIVED', updated_at = CURRENT_TIMESTAMP WHERE id = ?", id);
    }

    @Override
    public void unarchive(Long id) {
        jdbcTemplate.update(
                "UPDATE chat_session SET status = 'ACTIVE', updated_at = CURRENT_TIMESTAMP WHERE id = ?", id);
    }
}
