package cn.ray.runtime.infrastructure.adapter.repository.agent;

import cn.ray.application.agent.context.ContextSummaryRepository;
import cn.ray.application.agent.memory.MemoryRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

@Repository
@RequiredArgsConstructor
public class AgentStateRepositoryAdapter implements MemoryRepository, ContextSummaryRepository {
    private final JdbcTemplate jdbc;
    private static final RowMapper<Entry> MEMORY = (rs, row) -> new Entry(rs.getLong("id"),
            rs.getLong("user_id"), rs.getString("content"), (Long) rs.getObject("source_session_id"),
            rs.getTimestamp("updated_at").toLocalDateTime());

    @Override public List<Entry> list(long userId) {
        return jdbc.query("SELECT * FROM agent_memory WHERE user_id=? ORDER BY updated_at DESC,id DESC", MEMORY, userId);
    }

    @Override public Entry save(long userId, String content, float[] embedding, Long sourceSessionId) {
        return jdbc.queryForObject("""
                INSERT INTO agent_memory(user_id,content,content_hash,embedding,source_session_id)
                VALUES (?,?,?,?::vector,?)
                ON CONFLICT(user_id,content_hash) DO UPDATE SET
                embedding=COALESCE(EXCLUDED.embedding,agent_memory.embedding),updated_at=CURRENT_TIMESTAMP
                RETURNING *
                """, MEMORY, userId, content, hash(content), vector(embedding), sourceSessionId);
    }

    @Override public boolean update(long userId, long id, String content, float[] embedding) {
        return jdbc.update("""
                UPDATE agent_memory SET content=?,content_hash=?,embedding=?::vector,updated_at=CURRENT_TIMESTAMP
                WHERE id=? AND user_id=?
                """, content, hash(content), vector(embedding), id, userId) == 1;
    }

    @Override public boolean delete(long userId, long id) {
        return jdbc.update("DELETE FROM agent_memory WHERE id=? AND user_id=?", id, userId) == 1;
    }

    @Override public List<Entry> search(long userId, float[] embedding, int limit) {
        String value = vector(embedding);
        return jdbc.query("""
                SELECT * FROM agent_memory WHERE user_id=? AND embedding IS NOT NULL
                AND 1-(embedding <=> ?::vector)>=0.3
                ORDER BY embedding <=> ?::vector LIMIT ?
                """, MEMORY, userId, value, value, limit);
    }

    @Override public Optional<Summary> find(long userId, long sessionId) {
        return jdbc.query("SELECT covered_message_id,content FROM agent_context_summary WHERE user_id=? AND session_id=?",
                (rs, row) -> new Summary(rs.getLong(1), rs.getString(2)), userId, sessionId).stream().findFirst();
    }

    @Override public boolean advance(long userId, long sessionId, Summary summary) {
        return jdbc.update("""
                INSERT INTO agent_context_summary(user_id,session_id,covered_message_id,content)
                VALUES (?,?,?,?) ON CONFLICT(user_id,session_id) DO UPDATE SET
                covered_message_id=EXCLUDED.covered_message_id,content=EXCLUDED.content,updated_at=CURRENT_TIMESTAMP
                WHERE agent_context_summary.covered_message_id < EXCLUDED.covered_message_id
                """, userId, sessionId, summary.coveredMessageId(), summary.content()) == 1;
    }

    private static String hash(String content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String vector(float[] embedding) {
        if (embedding == null) return null;
        // 与当前 BGE-M3 和 document_chunk 的 1024 维保持一致。
        if (embedding.length != 1024) throw new IllegalArgumentException("记忆向量维度应为 1024");
        return "[" + java.util.stream.IntStream.range(0, embedding.length)
                .mapToObj(i -> Float.toString(embedding[i])).collect(Collectors.joining(",")) + "]";
    }
}
