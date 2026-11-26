package cn.ray.domain.agent.service.prompt;

import cn.ray.domain.agent.service.tool.ToolRegistry;

import cn.ray.domain.agent.model.valobj.AgentOptions;

/**
 * Agent 策略接口 - 定义不同场景的行为
 */
public interface AgentStrategy {
    
    /**
     * 策略名称
     */
    String name();
    
    /**
     * 配置可用工具
     */
    void configureTools(ToolRegistry registry);
    
    /**
     * 构建系统提示词
     */
    String buildSystemPrompt();
    
    /**
     * 获取 Agent 配置
     */
    AgentOptions getAgentOptions();
    
    /**
     * 是否自主决策（Agent 模式）
     */
    boolean isAutonomous();
}