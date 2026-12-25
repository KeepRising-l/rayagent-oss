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
public class KnowledgeGapEntity {
    private Long id;
    private Long userId;
    private Long sessionId;
    private String question;
    private String selectedText;
    private String userFeedback;
    /** ZERO_HIT / REFUSAL / USER_CORRECTION */
    private String triggerReason;
    /** OPEN / RESOLVED */
    private String status;
    private Long resolvedRevisionId;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
