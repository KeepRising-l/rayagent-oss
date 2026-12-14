package cn.ray.agent.service.chat.tool;

import cn.ray.agent.model.LlmMessage;

import java.util.List;
import java.util.Map;

/**
 * Agent 工具策略接口（全项目唯一保留的业务多态接口）。
 * 新增工具只需实现本接口并标上 @Component，Spring 会自动注入到 ReActAgentService 的 List<AgentTool> 中。
 */
public interface AgentTool {

    /** 工具唯一英文标识，对应 OpenAI function.name */
    String name();

    /** 写给大模型看的用途说明，决定模型何时触发该工具 */
    String description();

    /** 工具入参的 JSON Schema */
    Map<String, Object> parameterSchema();

    /** 执行工具，同时返回喂给大模型的观察文本（Observation）和前端展示用的引用列表 */
    ToolResult execute(String argumentsJson);

    /** 带鉴权与会话上下文的工具执行入口（默认透传到无状态 execute，有租户隔离要求的工具可按需覆写） */
    default ToolResult execute(String argumentsJson, AgentToolContext context) {
        return execute(argumentsJson);
    }

    record ToolResult(String contentForModel, List<LlmMessage.CitationItem> citations) {
        public static ToolResult textOnly(String contentForModel) {
            return new ToolResult(contentForModel, List.of());
        }
    }
}
