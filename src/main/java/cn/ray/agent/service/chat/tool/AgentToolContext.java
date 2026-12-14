package cn.ray.agent.service.chat.tool;

/**
 * 每次对话请求传给工具的受控运行时上下文（由鉴权与会话服务注入，绝不信任模型入参伪造）。
 */
public record AgentToolContext(Long userId, Long sessionId, String scopeTag) {
}
