package cn.ray.domain.agent.service.react;

import cn.ray.domain.agent.model.message.ChatMessage;
import cn.ray.domain.agent.model.message.ModelChunk;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** 一次模型流的订阅、结果收集与等待。每次调用独立，迟到回调不会影响下一次调用。 */
@Slf4j
final class ModelStreamCall implements Flow.Subscriber<ModelChunk> {

    record Result(String content, List<ChatMessage.ToolCall> toolCalls,
                  String finishReason, Throwable failure) {}

    private final CountDownLatch finished = new CountDownLatch(1);
    private final StringBuilder content = new StringBuilder();
    private final List<ChatMessage.ToolCall> toolCalls = new ArrayList<>();
    private final Consumer<String> deltaSink;
    private final Consumer<String> phaseSink;
    private Flow.Subscription subscription;
    private boolean terminated;
    private String finishReason;
    private Throwable failure;

    ModelStreamCall(Consumer<String> deltaSink) {
        this(deltaSink, null);
    }

    ModelStreamCall(Consumer<String> deltaSink, Consumer<String> phaseSink) {
        this.deltaSink = deltaSink;
        this.phaseSink = phaseSink;
    }

    @Override
    public void onSubscribe(Flow.Subscription incoming) {
        boolean reject;
        synchronized (this) {
            reject = terminated || subscription != null;
            if (!reject) subscription = incoming;
        }
        if (reject) {
            cancelSubscription(incoming);
        } else {
            incoming.request(Long.MAX_VALUE);
        }
    }

    @Override
    public synchronized void onNext(ModelChunk chunk) {
        if (terminated) return;
        if (chunk.getPhase() != null && phaseSink != null) {
            try {
                phaseSink.accept(chunk.getPhase());
            } catch (RuntimeException e) {
                log.debug("模型阶段回调失败", e);
            }
        }
        if (chunk.getContent() != null) {
            content.append(chunk.getContent());
            if (deltaSink != null) {
                try {
                    deltaSink.accept(chunk.getContent());
                } catch (RuntimeException e) {
                    log.debug("文本回调失败", e);
                }
            }
        }
        if (chunk.getToolCalls() != null) toolCalls.addAll(chunk.getToolCalls());
        if (chunk.getFinishReason() != null) finishReason = chunk.getFinishReason();
    }

    @Override
    public synchronized void onError(Throwable error) {
        if (terminated) return;
        failure = error;
        finish();
    }

    @Override
    public synchronized void onComplete() {
        if (!terminated) finish();
    }

    private void finish() {
        terminated = true;
        subscription = null;
        finished.countDown();
    }

    boolean await(Duration timeout) throws InterruptedException {
        return finished.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
    }

    synchronized Result result() {
        return new Result(content.toString(), List.copyOf(toolCalls), finishReason, failure);
    }

    /** cancel() 不保证收到 onComplete，因此必须自行释放等待。 */
    void cancel() {
        Flow.Subscription current;
        synchronized (this) {
            terminated = true;
            current = subscription;
            subscription = null;
            finished.countDown();
        }
        if (current != null) cancelSubscription(current);
    }

    private static void cancelSubscription(Flow.Subscription subscription) {
        try {
            subscription.cancel();
        } catch (RuntimeException e) {
            log.debug("上游订阅取消失败", e);
        }
    }
}
