package cn.ray.domain.agent.adapter.port;

import cn.ray.domain.agent.service.execution.CancellationSignal;

import cn.ray.domain.agent.model.message.ModelChunk;
import cn.ray.domain.agent.model.valobj.ModelConfig;
import cn.ray.domain.agent.model.message.ModelMessage;

import java.util.List;
import java.util.concurrent.Flow;

/**
 * 模型端口 - Agent 内核调用 LLM 的唯一接口
 */
public interface ModelPort {
    //流式输出
    Flow.Publisher<ModelChunk> stream(ModelConfig config, List<ModelMessage> messages);
    //非流式调用
    String generate(ModelConfig config, List<ModelMessage> messages);

    default String generate(ModelConfig config, List<ModelMessage> messages,
                            CancellationSignal cancellation) {
        if (cancellation != null && cancellation.isCancelled()) {
            throw new java.util.concurrent.CancellationException("模型请求已取消");
        }
        return generate(config, messages);
    }

    /** 非流式生成结果（含供应商可选返回的 Token 用量）；默认委托 generate 以兼容测试替身。 */
    record Generation(String content, ModelChunk.TokenUsage usage) {}

    default Generation generateWithUsage(ModelConfig config, List<ModelMessage> messages,
                                         CancellationSignal cancellation) {
        return new Generation(generate(config, messages, cancellation), null);
    }
}
