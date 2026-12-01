package cn.ray.agent.entity;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class IngestionTaskEntity {
    private String id;
    private Long documentId;
    private Long userId;
    private Long documentVersion;
    private String storageKey;
    private String fileName;
    private String tag;
    /** PENDING / PUBLISHED / PROCESSING / SUCCEEDED / FAILED / CANCELLED */
    private String status;
    private Integer attempts;
    private Integer publishAttempts;
    private LocalDateTime nextAttemptAt;
    private LocalDateTime publishedAt;
    private String leaseToken;
    private LocalDateTime leaseUntil;
    private String errorMessage;
    private LocalDateTime finishedAt;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    /** 发往 RabbitMQ 的极简载荷（只传任务主键与文档版本号，不把几十 MB 的文件内容塞进 MQ） */
    public record TaskMessage(String taskId, long documentVersion) {}
}
