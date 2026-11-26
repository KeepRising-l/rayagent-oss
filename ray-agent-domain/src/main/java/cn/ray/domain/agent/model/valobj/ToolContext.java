package cn.ray.domain.agent.model.valobj;

import lombok.Builder;
import lombok.Data;

/**
 * 工具上下文 - 执行工具时的上下文信息
 */
@Data
@Builder
public class ToolContext {
    
    /**
     * 当前用户 ID（用于权限校验）
     */
    private Long userId;
    
    /**
     * 当前会话 ID
     */
    private String sessionId;
    
    /**
     * 当前工作目录（可选）
     */
    private String workingDirectory;
}