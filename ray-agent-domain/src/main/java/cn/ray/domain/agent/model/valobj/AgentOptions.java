package cn.ray.domain.agent.model.valobj;

import cn.ray.domain.agent.adapter.port.ModelPort;

import lombok.Builder;
import lombok.Data;

/**
 * Agent 配置
 */
@Data
@Builder
public class AgentOptions {
    
    /**
     * 模型名称；null 时由 ModelPort 实现回退到其默认配置（application.yml llm.model），
     * 模型名的唯一配置来源，避免散落多处硬编码
     */
    private String model;
    
    /**
     * 系统提示词
     */
    private String systemPrompt;
    
    /**
     * 温度参数
     */
    @Builder.Default
    private double temperature = 0.7;
    
    /**
     * 最大生成 token 数
     */
    @Builder.Default
    private int maxTokens = 2048;
    
    /**
     * 单轮最大步数
     */
    @Builder.Default
    private int maxStepsPerTurn = 50;

    /** 上下文总预算，包含输入和预留输出；使用保守估算，需按实际模型配置。 */
    @Builder.Default
    private int contextWindowTokens = 16384;

    /** 单次送入模型的消息上限；人设模式在应用层压缩前保留完整未压缩段。 */
    @Builder.Default
    private int historyMessageLimit = 20;

    /**
     * BYOK 请求级配置：用户自己的对话模型 API Base URL
     */
    private String baseUrl;

    /**
     * BYOK 请求级配置：用户自己的 API Key
     */
    private String apiKey;

    /** 普通问答优先低延迟；不改变工具与知识库权限。 */
    private boolean fastReply;
}
