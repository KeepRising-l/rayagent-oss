package cn.ray.agent.entity;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDate;
import java.time.LocalDateTime;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class EvolutionTaskEntity {
    private String id;
    private Long userId;
    /** DOC_COMPILE / SESSION_REVIEW / WIKI_LINT */
    private String taskType;
    private LocalDate bizDate;
    /** AUTO / MANUAL / SCHEDULED */
    private String triggerSource;
    private String idempotentKey;
    private String payloadJson;
    /** PENDING / PUBLISHED / PROCESSING / SUCCEEDED / FAILED */
    private String status;
    private Integer attempts;
    private LocalDateTime nextAttemptAt;
    private String leaseToken;
    private LocalDateTime leaseUntil;
    private String resultSummary;
    private String errorMessage;
    private LocalDateTime finishedAt;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public record TaskMessage(String taskId, String taskType) {}
}
