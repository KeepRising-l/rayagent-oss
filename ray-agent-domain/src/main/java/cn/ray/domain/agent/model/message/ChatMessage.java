package cn.ray.domain.agent.model.message;

import cn.ray.domain.agent.service.tool.Tool;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.List;

/**
 * 聊天消息
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ChatMessage {
    
    /**
     * 消息 ID
     */
    private String id;
    
    /**
     * 角色：system / user / assistant / tool
     */
    private String role;
    
    /**
     * 消息内容
     */
    private String content;
    private List<String> imageUrls;
    
    /**
     * 工具调用（仅 assistant 消息）
     */
    private List<ToolCall> toolCalls;
    
    /**
     * 工具调用 ID（仅 tool 消息）
     */
    private String toolCallId;
    
    /**
     * 工具名称（仅 tool 消息）
     */
    private String toolName;
    
    /**
     * 创建时间
     */
    @Builder.Default
    private Instant createdAt = Instant.now();
    
    /**
     * 工具调用
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ToolCall {
        private String id;
        private String name;
        private String arguments;  //模型实际返回的工具调用
    }
}
