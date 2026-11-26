package cn.ray.domain.agent.model.valobj;

import lombok.Builder;
import lombok.Data;

import java.util.List;

/**
 * 模型调用配置
 */
@Data
@Builder(toBuilder = true)
public class ModelConfig {

    /**
     * 模型名称（如 mimo-v2.5-pro）
     */
    private String model;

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
     * 系统提示词
     */
    private String systemPrompt;

    /**
     * 请求级 API Base URL 覆写（BYOK）：非空时适配器用它替代全局 url
     */
    private String baseUrl;

    /**
     * 请求级 API Key 覆写（BYOK）：非空时适配器用它替代全局 key
     */
    private String apiKey;

    /**
     * 可用工具列表（传给模型触发结构化 tool_calls；null 表示无工具）
     */
    private List<ToolSchema> tools;

    /** 请求关闭模型思考；适配器仅对支持的模型发送对应参数。 */
    private boolean fastReply;

    /** 仅用于本次统一执行的预算与记录，模型适配器不将此字段发送给供应商。 */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private cn.ray.domain.agent.service.execution.ExecutionControl executionControl;

    /** 服务端已确认的追问文档，仅在已授权召回候选中收窄范围。 */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private Long retrievalDocumentId;

    /** 当 retrievalDocumentId 来自上一轮隐式单文档继承而非用户显式点选时置为 true，单文档 0 命中时允许回退授权范围重检。 */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private boolean retrievalDocumentFallback;
}
