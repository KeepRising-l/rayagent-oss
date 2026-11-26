package cn.ray.application.usage.service;

import cn.ray.domain.agent.model.message.ModelChunk;
import cn.ray.domain.agent.model.valobj.ModelConfig;
import cn.ray.domain.agent.model.message.ModelMessage;
import cn.ray.domain.agent.adapter.port.ModelPort;
import lombok.RequiredArgsConstructor;

import java.util.List;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.LongAdder;

/**
 * 带用量捕获的 ModelPort 装饰器
 *
 * <p>透传原始流的同时旁路抓取 usage，不影响下游订阅。
 * <p>装饰器模式：外层加横切能力（记账），内层仍是真实 LLM 适配器。
 * <p>一轮 ReAct 有多次 LLM 调用，这里对全部步骤<b>累加</b>（旧实现只留最后一次，用量严重少记）。
 */
@RequiredArgsConstructor
public class UsageCapturingModelPort implements ModelPort {

    private final ModelPort delegate;
    private final LongAdder promptTokens = new LongAdder();
    private final LongAdder completionTokens = new LongAdder();
    private final LongAdder totalTokens = new LongAdder();
    private volatile boolean usageReported;

    /** 全部已报告步骤的用量合计，null 表示供应商尚未返回 usage。 */
    public ModelChunk.TokenUsage totalUsage() {
        if (!usageReported) return null;
        return ModelChunk.TokenUsage.builder()
                .promptTokens((int) promptTokens.sum())
                .completionTokens((int) completionTokens.sum())
                .totalTokens((int) totalTokens.sum())
                .build();
    }

    public void reset() {
        usageReported = false;
        promptTokens.reset();
        completionTokens.reset();
        totalTokens.reset();
    }

    @Override
    public Flow.Publisher<ModelChunk> stream(ModelConfig config, List<ModelMessage> messages) {
        return downstream -> delegate.stream(config, messages).subscribe(new Flow.Subscriber<>() {
                    @Override
                    public void onSubscribe(Flow.Subscription upstream) {
                        // 透传 request/cancel，避免装饰器截断 Agent 到真实 HTTP 请求的取消信号。
                        downstream.onSubscribe(upstream);
                    }

                    @Override
                    public void onNext(ModelChunk chunk) {
                        if (chunk.getUsage() != null) {
                            promptTokens.add(chunk.getUsage().getPromptTokens());
                            completionTokens.add(chunk.getUsage().getCompletionTokens());
                            totalTokens.add(chunk.getUsage().getTotalTokens());
                            usageReported = true;
                        }
                        downstream.onNext(chunk);
                    }

                    @Override
                    public void onError(Throwable t) {
                        downstream.onError(t);
                    }

                    @Override
                    public void onComplete() {
                        downstream.onComplete();
                    }
                });
    }

    public void recordUsage(ModelChunk.TokenUsage usage) {
        if (usage == null) return;
        promptTokens.add(usage.getPromptTokens());
        completionTokens.add(usage.getCompletionTokens());
        totalTokens.add(usage.getTotalTokens());
        usageReported = true;
    }

    @Override
    public String generate(ModelConfig config, List<ModelMessage> messages) {
        return generate(config, messages, cn.ray.domain.agent.service.execution.CancellationSignal.none());
    }

    @Override
    public String generate(ModelConfig config, List<ModelMessage> messages,
                           cn.ray.domain.agent.service.execution.CancellationSignal cancellation) {
        return generateWithUsage(config, messages, cancellation).content();
    }

    @Override
    public Generation generateWithUsage(ModelConfig config, List<ModelMessage> messages,
                                        cn.ray.domain.agent.service.execution.CancellationSignal cancellation) {
        Generation result = delegate.generateWithUsage(config, messages, cancellation);
        if (result == null) {
            result = new Generation(delegate.generate(config, messages, cancellation), null);
        }
        recordUsage(result.usage());
        return result;
    }
}
