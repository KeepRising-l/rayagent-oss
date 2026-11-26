package cn.ray.domain.agent.model.message;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 模型流式返回块
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ModelChunk {
    
    /**
     * 是否为最后一个块
     */
    private boolean done;
    
    /**
     * 生成的文本片段
     */
    private String content;

    /** 实际收到的模型阶段，不包含推理原文：thinking / answering / tool_preparing。 */
    private String phase;
    
    /**
     * 工具调用（如果有）
     */
    private List<ChatMessage.ToolCall> toolCalls;
    
    /**
     * token 使用量
     */
    private TokenUsage usage;

    /**
     * 结束原因（choices[0].finish_reason）：stop / length / tool_calls 等。
     * length 表示输出被 max_tokens 截断，驱动层据此触发续写。
     */
    private String finishReason;
    
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class TokenUsage {
        private int promptTokens;
        private int completionTokens;
        private int totalTokens;
    }
}
