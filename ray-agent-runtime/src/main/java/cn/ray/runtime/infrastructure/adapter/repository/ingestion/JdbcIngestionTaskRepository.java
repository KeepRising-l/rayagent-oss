package cn.ray.runtime.infrastructure.adapter.repository.ingestion;

import cn.ray.application.kb.ingestion.IngestionTask;
import cn.ray.application.kb.ingestion.IngestionTaskRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.util.*;

@Repository
@RequiredArgsConstructor
public class JdbcIngestionTaskRepository implements IngestionTaskRepository {
    private final JdbcTemplate jdbc;
    private static final RowMapper<IngestionTask> MAPPER = (rs, n) -> new IngestionTask(
            rs.getObject("id", UUID.class), rs.getLong("document_id"), rs.getLong("user_id"),
            rs.getLong("document_version"), rs.getString("storage_key"), rs.getString("file_name"),
            rs.getString("tag"), IngestionTask.Status.valueOf(rs.getString("status")),
            rs.getInt("attempts"), rs.getString("error_message"),
            rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("updated_at").toInstant());

    @Override public long nextDocumentVersion(Long documentId) {
        Long version = jdbc.queryForObject("UPDATE document SET ingest_version = ingest_version + 1 WHERE id = ? AND is_deleted = false RETURNING ingest_version",
                Long.class, documentId);
        if (version == null) throw new IllegalStateException("文档不存在");
        return version;
    }

    @Override public boolean isCurrentVersion(IngestionTask task) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM document
                WHERE id = ? AND user_id = ? AND ingest_version = ? AND is_deleted = false)
                """, Boolean.class, task.documentId(), task.userId(), task.documentVersion()));
    }

    @Override public void insert(IngestionTask task) {
        jdbc.update("""
                INSERT INTO document_ingestion_task
                (id, document_id, user_id, document_version, storage_key, file_name, tag, status)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'PENDING')
                """, task.id(), task.documentId(), task.userId(), task.documentVersion(),
                task.storageKey(), task.fileName(), task.tag());
    }

    @Override public Optional<IngestionTask> find(UUID id) {
        return jdbc.query("SELECT * FROM document_ingestion_task WHERE id = ?", MAPPER, id).stream().findFirst();
    }

    @Override public List<IngestionTask> latest(Collection<Long> ids, Long userId) {
        if (ids == null || ids.isEmpty()) return List.of();
        String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
        List<Object> args = new ArrayList<>();
        args.add(userId);
        args.addAll(ids);
        return jdbc.query("SELECT DISTINCT ON (document_id) * FROM document_ingestion_task WHERE user_id = ? AND document_id IN ("
                + placeholders + ") ORDER BY document_id, document_version DESC", MAPPER, args.toArray());
    }

    @Override public List<IngestionTask> publishable(int limit, Duration redeliveryAfter) {
        return jdbc.query("""
                SELECT * FROM document_ingestion_task
                WHERE (status = 'PENDING' AND next_attempt_at <= now())
                   OR (status = 'PUBLISHED' AND published_at < now() - (? * interval '1 second'))
                ORDER BY next_attempt_at, created_at LIMIT ?
                """, MAPPER, redeliveryAfter.toSeconds(), limit);
    }

    @Override public void published(UUID id) {
        jdbc.update("""
                UPDATE document_ingestion_task SET status = 'PUBLISHED', published_at = now(),
                publish_attempts = publish_attempts + 1, updated_at = now()
                WHERE id = ? AND status IN ('PENDING', 'PUBLISHED')
                """, id);
    }

    @Override public void publishFailed(UUID id) {
        jdbc.update("""
                UPDATE document_ingestion_task SET status = 'PENDING',
                next_attempt_at = now() + (LEAST(60, POWER(2, LEAST(publish_attempts, 6))) * interval '1 second'),
                publish_attempts = publish_attempts + 1, error_message = '消息投递未确认，等待重试', updated_at = now()
                WHERE id = ? AND status IN ('PENDING', 'PUBLISHED')
                """, id);
    }

    @Override public boolean claim(UUID id, UUID token, Duration lease, int maxAttempts) {
        return jdbc.update("""
                UPDATE document_ingestion_task SET status = 'PROCESSING', attempts = attempts + 1,
                lease_token = ?, lease_until = now() + (? * interval '1 second'),
                error_message = NULL, updated_at = now()
                WHERE id = ? AND attempts < ? AND
                ((status = 'PENDING' AND next_attempt_at <= now()) OR status = 'PUBLISHED')
                """, token, lease.toSeconds(), id, maxAttempts) == 1;
    }

    @Override public boolean ownsLease(UUID id, UUID token) {
        return !jdbc.query("""
                SELECT id FROM document_ingestion_task WHERE id = ? AND lease_token = ?
                AND status = 'PROCESSING' AND lease_until > now() FOR UPDATE
                """, (rs, n) -> rs.getObject(1, UUID.class), id, token).isEmpty();
    }

    @Override public boolean renew(UUID id, UUID token, Duration lease) {
        return jdbc.update("""
                UPDATE document_ingestion_task SET lease_until = now() + (? * interval '1 second'), updated_at = now()
                WHERE id = ? AND lease_token = ? AND status = 'PROCESSING' AND lease_until > now()
                """, lease.toSeconds(), id, token) == 1;
    }

    @Override public boolean succeed(UUID id, UUID token) {
        return jdbc.update("""
                UPDATE document_ingestion_task SET status = 'SUCCEEDED', lease_token = NULL,
                lease_until = NULL, finished_at = now(), updated_at = now(), error_message = NULL
                WHERE id = ? AND lease_token = ? AND status = 'PROCESSING' AND lease_until > now()
                """, id, token) == 1;
    }

    @Override public Optional<IngestionTask.Status> fail(UUID id, UUID token, int maxAttempts,
                                                       Duration delay, String error) {
        return transitionFailure("id = ? AND lease_token = ? AND lease_until > now()",
                maxAttempts, delay, error, id, token);
    }

    @Override public List<IngestionTask> expired(int limit) {
        return jdbc.query("""
                SELECT * FROM document_ingestion_task WHERE status = 'PROCESSING' AND lease_until <= now()
                ORDER BY lease_until LIMIT ?
                """, MAPPER, limit);
    }

    @Override public Optional<IngestionTask.Status> expire(UUID id, int maxAttempts, Duration delay, String error) {
        return transitionFailure("id = ? AND lease_until <= now()", maxAttempts, delay, error, id);
    }

    private Optional<IngestionTask.Status> transitionFailure(String condition, int maxAttempts,
                                                             Duration delay, String error, Object... ids) {
        List<Object> args = new ArrayList<>(List.of(maxAttempts, delay.toSeconds(), maxAttempts, error));
        args.addAll(Arrays.asList(ids));
        return jdbc.query("""
                UPDATE document_ingestion_task SET
                status = CASE WHEN attempts < ? THEN 'PENDING' ELSE 'FAILED' END,
                next_attempt_at = now() + (? * interval '1 second'),
                finished_at = CASE WHEN attempts < ? THEN NULL ELSE now() END,
                lease_token = NULL, lease_until = NULL, error_message = ?, updated_at = now()
                WHERE status = 'PROCESSING' AND
                """ + condition + " RETURNING status", (rs, n) -> IngestionTask.Status.valueOf(rs.getString(1)),
                args.toArray()).stream().findFirst();
    }

    @Override public void cancel(UUID id) {
        jdbc.update("""
                UPDATE document_ingestion_task SET status = 'CANCELLED', lease_token = NULL, lease_until = NULL,
                finished_at = now(), updated_at = now() WHERE id = ? AND status NOT IN ('SUCCEEDED', 'CANCELLED')
                """, id);
    }

    @Override public void cancelForDocument(Long documentId) {
        jdbc.update("""
                UPDATE document_ingestion_task SET status = 'CANCELLED', lease_token = NULL, lease_until = NULL,
                finished_at = now(), updated_at = now()
                WHERE document_id = ? AND status NOT IN ('SUCCEEDED', 'CANCELLED')
                """, documentId);
    }

    @Override public boolean retry(UUID id) {
        return jdbc.update("""
                UPDATE document_ingestion_task SET status = 'PENDING', attempts = 0, publish_attempts = 0,
                next_attempt_at = now(), published_at = NULL, lease_token = NULL, lease_until = NULL,
                finished_at = NULL, error_message = NULL, updated_at = now() WHERE id = ? AND status = 'FAILED'
                """, id) == 1;
    }

    @Override public List<String> obsoleteStorageKeys(Long documentId, String keepStorageKey) {
        if (documentId == null || keepStorageKey == null || keepStorageKey.isBlank()) return List.of();
        return jdbc.queryForList("""
                SELECT DISTINCT storage_key FROM document_ingestion_task
                WHERE document_id = ? AND storage_key IS NOT NULL AND storage_key <> ?
                """, String.class, documentId, keepStorageKey);
    }
}
