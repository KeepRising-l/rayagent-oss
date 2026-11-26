package cn.ray.domain.agent.model.message;

import cn.ray.domain.agent.service.tool.Tool;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 模型消息
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ModelMessage {

    /**
     * 角色：system / user / assistant / tool
     */
    private String role;

    /**
     * 消息内容
     */
    private String content;
    /** 用户消息的视觉输入，使用经过附件服务校验的data URL。 */
    private List<String> imageUrls;

    /**
     * assistant 消息携带的工具调用（工具执行后回传给模型续步推理）
     */
    private List<ChatMessage.ToolCall> toolCalls;

    /**
     * tool 消息关联的工具调用 ID（OpenAI 协议要求）
     */
    private String toolCallId;
}
