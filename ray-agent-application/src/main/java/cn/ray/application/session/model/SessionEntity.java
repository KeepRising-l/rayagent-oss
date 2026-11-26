package cn.ray.application.session.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * 会话实体 - 对应 chat_session 表（REQ-V2 §3）
 *
 * <p>会话是「一次提问交互的容器」，带模式与检索作用域；消息挂在会话下。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SessionEntity {

    private Long id;

    private Long userId;

    /**
     * 模式：KB / AGENT
     * <p>模拟面试不再是独立模式，而是 KB 模式下的一个应用场景（见 {@link #applicationType}）。
     */
    private String mode;

    private String title;

    /**
     * 检索作用域：null 或 "ALL" = 全库；标签名；"document:{id}" = 单篇文档（面试素材 / 精读）
     * <p>V2：作用域为会话级属性，存续期内不可更改。
     */
    private String scopeTag;

    /**
     * ACTIVE / ARCHIVED / DELETED
     */
    private String status;

    /**
     * 应用场景（与 mode 正交）：chat（普通问答）/ interview（模拟面试）/ deep_read（精读单篇）
     */
    private String applicationType;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
