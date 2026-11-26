package cn.ray.application.session.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * 消息实体 - 对应 chat_message 表
 *
 * <p>会话内一问一答；role 区分 USER / ASSISTANT；citations 存引用 JSON。
 */
@Data
@Builder(toBuilder = true)
@NoArgsConstructor
@AllArgsConstructor
public class MessageEntity {

    private Long id;

    private Long sessionId;

    private Long userId;

    /**
     * USER / ASSISTANT
     */
    private String role;

    private String content;

    /**
     * DONE = 完整回答；CANCELLED = 用户取消生成的半截回答（F-37）
     */
    private String status;

    /**
     * 引用 JSON 文本（可空）：KB 卡片数组或网络来源 URL 列表
     */
    private String citationsJson;
    /** 用户附件的ID、名称和类型；不保存Base64或文档正文。 */
    private String attachmentsJson;
    /** 服务端生成的来源与主题快照，随回答原子保存。旧消息可为空。 */
    private String conversationStateJson;

    private LocalDateTime createdAt;
}
