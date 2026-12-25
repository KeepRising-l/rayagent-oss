package cn.ray.agent.entity;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * Wiki 修订与版本快照实体：支持自动生效后留痕审计与一键回滚。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class WikiRevisionEntity {
    private Long id;
    private Long userId;
    private Long pageId;
    private Integer baseVersion;
    private Integer targetVersion;
    /** DOC_INGEST / SESSION_REVIEW / GAP_FEEDBACK / LINT_FIX / MANUAL */
    private String triggerType;
    /** CREATE / MERGE / LINT / ROLLBACK */
    private String action;
    private String proposedTitle;
    private String proposedSummary;
    private String proposedContent;
    private String previousTitle;
    private String previousSummary;
    private String previousContent;
    private String diffSummary;
    private String conflictNote;
    private String sourceRefJson;
    /** PENDING / APPLIED / REJECTED / ROLLED_BACK */
    private String status;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
