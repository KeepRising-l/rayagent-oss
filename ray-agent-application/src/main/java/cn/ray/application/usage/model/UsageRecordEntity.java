package cn.ray.application.usage.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * Token 用量记录 - 对应 usage_record 表
 *
 * <p>REQ-V2 §5.6：旁路采集、与会话删除解耦。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class UsageRecordEntity {

    private Long id;

    private Long userId;

    private Long sessionId;

    private String mode;

    private Integer promptTokens;

    private Integer completionTokens;

    private Integer totalTokens;

    private LocalDateTime createdAt;
}
