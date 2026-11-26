package cn.ray.application.kb.ingestion;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** 条件更新实现领取、幂等、租约与重试；涉及文档的写入统一先锁文档再更新任务。 */
public interface IngestionTaskRepository {
    long nextDocumentVersion(Long documentId);
    boolean isCurrentVersion(IngestionTask task);
    void insert(IngestionTask task);
    Optional<IngestionTask> find(UUID id);
    List<IngestionTask> latest(Collection<Long> documentIds, Long userId);
    List<IngestionTask> publishable(int limit, Duration redeliveryAfter);
    void published(UUID id);
    void publishFailed(UUID id);
    boolean claim(UUID id, UUID token, Duration lease, int maxAttempts);
    boolean ownsLease(UUID id, UUID token);
    boolean renew(UUID id, UUID token, Duration lease);
    boolean succeed(UUID id, UUID token);
    Optional<IngestionTask.Status> fail(UUID id, UUID token, int maxAttempts, Duration delay, String error);
    List<IngestionTask> expired(int limit);
    Optional<IngestionTask.Status> expire(UUID id, int maxAttempts, Duration delay, String error);
    void cancel(UUID id);
    void cancelForDocument(Long documentId);
    boolean retry(UUID id);
    default List<String> obsoleteStorageKeys(Long documentId, String keepStorageKey) { return List.of(); }
}
