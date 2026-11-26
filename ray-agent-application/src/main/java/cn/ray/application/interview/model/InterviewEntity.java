package cn.ray.application.interview.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * 面试实体 - 对应 interview 表（F-27 报告留存）
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class InterviewEntity {

    private Long id;

    private Long userId;

    private Long sessionId;

    private Long documentId;

    private String documentTitle;

    /**
     * IN_PROGRESS / COMPLETED / FAILED
     */
    private String status;

    /**
     * 面试总结报告（亮点/不足/建议）
     */
    private String report;

    /**
     * NONE / READY / FAILED
     */
    private String reportStatus;

    private LocalDateTime createdAt;

    private LocalDateTime finishedAt;
}
