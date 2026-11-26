package cn.ray.runtime.infrastructure.adapter.repository.feedback;

import cn.ray.application.feedback.port.FeedbackRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 用户建议 / BUG 反馈仓储实现
 */
@Repository
@RequiredArgsConstructor
public class FeedbackRepositoryImpl implements FeedbackRepository {

    private final JdbcTemplate jdbcTemplate;

    @Override
    public void save(Long userId, String type, String content) {
        jdbcTemplate.update("""
            INSERT INTO sys_feedback (user_id, type, content, created_at)
            VALUES (?, ?, ?, ?)
            """, userId, type, content, LocalDateTime.now());
    }

    @Override
    public List<Map<String, Object>> listByUser(Long userId) {
        return jdbcTemplate.query("""
            SELECT id, type, content, status, admin_reply, created_at, replied_at
            FROM sys_feedback
            WHERE user_id = ?
            ORDER BY id DESC
            LIMIT 30
            """, (rs, rowNum) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", rs.getLong("id"));
            row.put("type", rs.getString("type"));
            row.put("content", rs.getString("content"));
            row.put("status", rs.getString("status"));
            row.put("adminReply", rs.getString("admin_reply"));
            row.put("createdAt", rs.getTimestamp("created_at"));
            row.put("repliedAt", rs.getTimestamp("replied_at"));
            return row;
        }, userId);
    }
}
