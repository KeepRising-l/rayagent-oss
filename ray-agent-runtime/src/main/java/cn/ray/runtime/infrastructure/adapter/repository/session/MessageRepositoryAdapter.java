package cn.ray.runtime.infrastructure.adapter.repository.session;

import cn.ray.application.session.model.MessageEntity;
import cn.ray.application.session.port.MessageRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * 消息仓储适配器 - JdbcTemplate 实现
 */
@Repository
@RequiredArgsConstructor
public class MessageRepositoryAdapter implements MessageRepository {

    private final JdbcTemplate jdbcTemplate;

    @Override
    public boolean compareAndSetContent(Long messageId, Long sessionId, Long userId, String expected, String updated) {
        return jdbcTemplate.update("UPDATE chat_message SET content = ? WHERE id = ? AND session_id = ? AND user_id = ? AND role = 'ASSISTANT' AND content = ?",
                updated, messageId, sessionId, userId, expected) == 1;
    }

    private static final RowMapper<MessageEntity> MAPPER = (rs, rowNum) -> MessageEntity.builder()
            .id(rs.getLong("id"))
            .sessionId(rs.getLong("session_id"))
            .userId(rs.getLong("user_id"))
            .role(rs.getString("role"))
            .content(rs.getString("content"))
            .status(rs.getString("status"))
            .citationsJson(rs.getString("citations"))
            .attachmentsJson(rs.getString("attachments"))
            .conversationStateJson(rs.getString("conversation_state"))
            .createdAt(rs.getTimestamp("created_at") == null ? null : rs.getTimestamp("created_at").toLocalDateTime())
            .build();

    /**
     * 写消息与刷新会话 updated_at 两步同事务：第二步失败不再留下「消息在但排序未变」的中间态
     */
    @Override
    @Transactional
    public MessageEntity save(MessageEntity message) {
        if (message.getId() == null) {
            String sql = """
                INSERT INTO chat_message (session_id, user_id, role, content, status, citations, attachments, conversation_state)
                VALUES (?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?::jsonb) RETURNING id
                """;
            // citations 为 null 时 ?::jsonb 的显式类型让 null 绑定成立
            Long id = jdbcTemplate.queryForObject(sql, Long.class,
                    message.getSessionId(),
                    message.getUserId(),
                    message.getRole(),
                    message.getContent(),
                    message.getStatus() == null ? "DONE" : message.getStatus(),
                    message.getCitationsJson(), message.getAttachmentsJson(), message.getConversationStateJson());
            message.setId(id);
            // 刷新会话 updated_at，保证列表倒序正确
            jdbcTemplate.update(
                    "UPDATE chat_session SET updated_at = CURRENT_TIMESTAMP WHERE id = ?",
                    message.getSessionId());
        }
        return message;
    }

    @Override
    public List<MessageEntity> findBySessionId(Long sessionId) {
        return jdbcTemplate.query(
                "SELECT * FROM chat_message WHERE session_id = ? ORDER BY id ASC",
                MAPPER, sessionId);
    }

    @Override
    public List<MessageEntity> findRecentBySessionId(Long sessionId, int limit) {
        // 先倒序取最近 limit 条再正序回排：LIMIT 下推到 SQL，长会话不全量加载
        return jdbcTemplate.query("""
                SELECT * FROM (
                    SELECT * FROM chat_message WHERE session_id = ? ORDER BY id DESC LIMIT ?
                ) recent ORDER BY id ASC
                """, MAPPER, sessionId, limit);
    }
}
