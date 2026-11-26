package cn.ray.application.kb.ingestion;

import java.time.Instant;
import java.util.UUID;

/** 数据库任务同时是待投递消息记录；消息只携带 id 和文档版本。 */
public record IngestionTask(UUID id, Long documentId, Long userId, long documentVersion,
                            String storageKey, String fileName, String tag, Status status,
                            int attempts, String errorMessage, Instant createdAt, Instant updatedAt) {
    public enum Status { PENDING, PUBLISHED, PROCESSING, SUCCEEDED, FAILED, CANCELLED }

    public record Message(UUID taskId, long documentVersion, int formatVersion) {}
    public record Accepted(Long documentId, UUID taskId, long documentVersion, int chunkCount) {}
    public record View(UUID taskId, Long documentId, long documentVersion, Status status,
                       int attempts, String errorMessage, Instant createdAt, Instant updatedAt) {
        public static View of(IngestionTask task) {
            return new View(task.id(), task.documentId(), task.documentVersion(), task.status(),
                    task.attempts(), task.errorMessage(), task.createdAt(), task.updatedAt());
        }
    }
}
