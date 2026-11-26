package cn.ray.domain.agent.service.execution;

import cn.ray.domain.agent.adapter.port.ModelPort;
import cn.ray.domain.agent.model.message.ModelChunk;
import cn.ray.domain.agent.model.message.ModelMessage;
import cn.ray.domain.agent.model.valobj.ModelConfig;

import java.util.List;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicReference;

/** 在实际模型端口前预占一次调用，记录流终态和供应商用量，原样转发模型事件。 */
public final class BudgetedModelPort implements ModelPort {
    private final ModelPort delegate;
    private final ExecutionControl control;
    public BudgetedModelPort(ModelPort delegate, ExecutionControl control) {
        this.delegate = delegate;
        this.control = control;
    }
    @Override public Flow.Publisher<ModelChunk> stream(ModelConfig config, List<ModelMessage> messages) {
        return downstream -> {
            var call = control.beginModel();
            var usage = new AtomicReference<ModelChunk.TokenUsage>();
            try {
                delegate.stream(config, messages).subscribe(new Flow.Subscriber<>() {
                    @Override public void onSubscribe(Flow.Subscription upstream) {
                        downstream.onSubscribe(new Flow.Subscription() {
                            @Override public void request(long count) { upstream.request(count); }
                            @Override public void cancel() {
                                try { upstream.cancel(); }
                                finally { call.end(ExecutionControl.Outcome.CANCELLED, usage.get()); }
                            }
                        });
                    }
                    @Override public void onNext(ModelChunk chunk) {
                        if (chunk.getUsage() != null) usage.set(chunk.getUsage());
                        if (chunk.isDone()) call.end(ExecutionControl.Outcome.COMPLETED, usage.get());
                        downstream.onNext(chunk);
                    }
                    @Override public void onError(Throwable failure) {
                        call.end(ExecutionControl.Outcome.FAILED, usage.get());
                        downstream.onError(failure);
                    }
                    @Override public void onComplete() {
                        call.end(ExecutionControl.Outcome.COMPLETED, usage.get());
                        downstream.onComplete();
                    }
                });
            } catch (RuntimeException failure) {
                call.end(ExecutionControl.Outcome.FAILED, usage.get());
                throw failure;
            }
        };
    }
    @Override public String generate(ModelConfig config, List<ModelMessage> messages) {
        return generate(config, messages, CancellationSignal.none());
    }
    @Override public String generate(ModelConfig config, List<ModelMessage> messages, CancellationSignal cancellation) {
        return generateWithUsage(config, messages, cancellation).content();
    }
    @Override public Generation generateWithUsage(ModelConfig config, List<ModelMessage> messages, CancellationSignal cancellation) {
        var call = control.beginModel();
        try {
            Generation result = delegate.generateWithUsage(config, messages, cancellation);
            if (result == null) {
                result = new Generation(delegate.generate(config, messages, cancellation), null);
            }
            if (result.usage() != null && cancellation != null && cancellation.usageListener() != null) {
                cancellation.usageListener().accept(result.usage());
            }
            call.end(ExecutionControl.Outcome.COMPLETED, result.usage());
            return result;
        } catch (java.util.concurrent.CancellationException cancelled) {
            call.end(ExecutionControl.Outcome.CANCELLED, null);
            throw cancelled;
        } catch (RuntimeException failure) {
            boolean wasCancelled = cancellation != null && cancellation.isCancelled();
            call.end(wasCancelled ? ExecutionControl.Outcome.CANCELLED : ExecutionControl.Outcome.FAILED, null);
            throw failure;
        }
    }
}
