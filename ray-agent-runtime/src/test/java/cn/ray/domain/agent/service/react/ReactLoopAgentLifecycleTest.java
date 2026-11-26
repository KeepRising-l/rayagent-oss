package cn.ray.domain.agent.service.react;

import cn.ray.domain.agent.service.tool.InMemoryToolRegistry;

import cn.ray.domain.agent.model.valobj.AgentOptions;
import cn.ray.domain.agent.model.message.ModelChunk;
import cn.ray.domain.agent.model.valobj.ModelConfig;
import cn.ray.domain.agent.model.message.ModelMessage;
import cn.ray.domain.agent.adapter.port.ModelPort;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class ReactLoopAgentLifecycleTest {

    @Test
    void cancellationWhileQueuedCannotBeResetWhenTheTaskStarts() throws Exception {
        Queue<Runnable> tasks = new ArrayDeque<>();
        AtomicInteger calls = new AtomicInteger();
        ReactLoopAgent agent = agent(model(subscriber -> {
            calls.incrementAndGet();
            answer(subscriber, "不应执行");
        }), tasks::add, Duration.ofSeconds(1));

        CompletableFuture<String> response = agent.send("问题");
        agent.cancel();
        tasks.remove().run();

        assertEquals("对话已被中止", response.get(1, TimeUnit.SECONDS));
        assertEquals(0, calls.get());
        assertTrue(agent.getHistory().isEmpty());
    }

    @Test
    void rejectedSubmissionCompletesExceptionallyAndDoesNotPoisonTheNextSend() throws Exception {
        AtomicBoolean reject = new AtomicBoolean(true);
        Executor executor = task -> {
            if (reject.getAndSet(false)) throw new RejectedExecutionException("队列已满");
            task.run();
        };
        ReactLoopAgent agent = agent(model(subscriber -> answer(subscriber, "成功")),
                executor, Duration.ofSeconds(1));

        CompletableFuture<String> rejected = agent.send("被拒绝的问题");
        ExecutionException error = assertThrows(ExecutionException.class,
                () -> rejected.get(1, TimeUnit.SECONDS));

        assertInstanceOf(RejectedExecutionException.class, error.getCause());
        assertTrue(agent.getHistory().isEmpty());
        assertEquals("成功", agent.send("新问题").get(1, TimeUnit.SECONDS));
        assertEquals(2, agent.getHistory().size());
    }

    @Test
    void concurrentSendsAreRejectedButSequentialSendsKeepHistory() throws Exception {
        Queue<Runnable> tasks = new ArrayDeque<>();
        ReactLoopAgent agent = agent(model(subscriber -> answer(subscriber, "回答")),
                tasks::add, Duration.ofSeconds(1));
        CompletableFuture<String> first = agent.send("第一问");
        CompletableFuture<String> overlapping = agent.send("并发问题");

        ExecutionException error = assertThrows(ExecutionException.class,
                () -> overlapping.get(1, TimeUnit.SECONDS));
        assertInstanceOf(IllegalStateException.class, error.getCause());
        tasks.remove().run();
        assertEquals("回答", first.get(1, TimeUnit.SECONDS));

        CompletableFuture<String> second = agent.send("第二问");
        tasks.remove().run();
        assertEquals("回答", second.get(1, TimeUnit.SECONDS));
        assertEquals(List.of("第一问", "回答", "第二问", "回答"),
                agent.getHistory().stream().map(message -> message.getContent()).toList());
    }

    @Test
    void timeoutCancelsTheUpstreamAndLateCallbacksCannotAffectTheNextCall() throws Exception {
        AtomicReference<Flow.Subscriber<? super ModelChunk>> old = new AtomicReference<>();
        AtomicBoolean upstreamCancelled = new AtomicBoolean();
        AtomicInteger calls = new AtomicInteger();
        ModelPort port = model(subscriber -> {
            if (calls.getAndIncrement() == 0) {
                old.set(subscriber);
                subscriber.onSubscribe(idleSubscription(upstreamCancelled, new CountDownLatch(0)));
            } else {
                old.get().onNext(ModelChunk.builder().content("迟到文本").build());
                old.get().onComplete();
                answer(subscriber, "新回答");
            }
        });
        ReactLoopAgent agent = agent(port, Runnable::run, Duration.ofMillis(20));
        StringBuilder deltas = new StringBuilder();
        agent.setStreamDeltaSink(deltas::append);

        assertTrue(agent.send("超时问题").get(1, TimeUnit.SECONDS).contains("超时"));
        assertTrue(upstreamCancelled.get());
        assertEquals("新回答", agent.send("下一问").get(1, TimeUnit.SECONDS));
        assertEquals("新回答", deltas.toString());
        assertFalse(agent.getHistory().stream().anyMatch(message -> "迟到文本".equals(message.getContent())));
    }

    @Test
    void closeCancelsAnActiveCallClearsHistoryAndRejectsFurtherSends() throws Exception {
        CountDownLatch subscribed = new CountDownLatch(1);
        AtomicBoolean upstreamCancelled = new AtomicBoolean();
        ModelPort port = model(subscriber ->
                subscriber.onSubscribe(idleSubscription(upstreamCancelled, subscribed)));
        ReactLoopAgent agent = new ReactLoopAgent("close", AgentOptions.builder().build(),
                1L, port, new InMemoryToolRegistry());
        CompletableFuture<String> response = agent.send("问题");
        assertTrue(subscribed.await(5, TimeUnit.SECONDS));

        agent.close();

        assertEquals("对话已被中止", response.get(5, TimeUnit.SECONDS));
        assertTrue(upstreamCancelled.get());
        assertTrue(agent.getHistory().isEmpty());
        assertThrows(ExecutionException.class, () -> agent.send("关闭后发送").get(1, TimeUnit.SECONDS));
    }

    @Test
    void subscriptionArrivingAfterCancellationIsImmediatelyCancelled() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        AtomicReference<Flow.Subscriber<? super ModelChunk>> captured = new AtomicReference<>();
        ModelPort port = model(subscriber -> {
            captured.set(subscriber);
            started.countDown();
        });
        ReactLoopAgent agent = new ReactLoopAgent("late", AgentOptions.builder().build(),
                1L, port, new InMemoryToolRegistry());
        CompletableFuture<String> response = agent.send("问题");
        assertTrue(started.await(5, TimeUnit.SECONDS));
        agent.cancel();
        AtomicBoolean cancelled = new AtomicBoolean();
        CountDownLatch requested = new CountDownLatch(1);

        captured.get().onSubscribe(idleSubscription(cancelled, requested));

        assertTrue(cancelled.get());
        assertEquals(1, requested.getCount(), "取消后不得再向迟到订阅请求数据");
        assertEquals("对话已被中止", response.get(5, TimeUnit.SECONDS));
    }

    @Test
    void cancellingTheReturnedFuturePropagatesToTheModelSubscription() throws Exception {
        CountDownLatch subscribed = new CountDownLatch(1);
        AtomicBoolean upstreamCancelled = new AtomicBoolean();
        ModelPort port = model(subscriber ->
                subscriber.onSubscribe(idleSubscription(upstreamCancelled, subscribed)));
        ReactLoopAgent agent = new ReactLoopAgent("future", AgentOptions.builder().build(),
                1L, port, new InMemoryToolRegistry());
        CompletableFuture<String> response = agent.send("问题");
        assertTrue(subscribed.await(5, TimeUnit.SECONDS));

        assertTrue(response.cancel(true));

        assertTrue(upstreamCancelled.get());
        agent.close();
    }

    @Test
    void historyCannotBeClearedDuringAnActiveTurn() throws Exception {
        Queue<Runnable> tasks = new ArrayDeque<>();
        ReactLoopAgent agent = agent(model(subscriber -> answer(subscriber, "回答")),
                tasks::add, Duration.ofSeconds(1));
        CompletableFuture<String> response = agent.send("问题");

        assertThrows(IllegalStateException.class, agent::clearHistory);

        tasks.remove().run();
        response.get(1, TimeUnit.SECONDS);
        agent.clearHistory();
        assertTrue(agent.getHistory().isEmpty());
    }

    private static ReactLoopAgent agent(ModelPort port, Executor executor, Duration timeout) {
        return new ReactLoopAgent("test", AgentOptions.builder().build(), 1L,
                port, new InMemoryToolRegistry(), executor, timeout);
    }

    private static ModelPort model(Consumer<Flow.Subscriber<? super ModelChunk>> behavior) {
        return new ModelPort() {
            @Override
            public Flow.Publisher<ModelChunk> stream(ModelConfig config, List<ModelMessage> messages) {
                return behavior::accept;
            }

            @Override
            public String generate(ModelConfig config, List<ModelMessage> messages) {
                throw new UnsupportedOperationException();
            }
        };
    }

    private static void answer(Flow.Subscriber<? super ModelChunk> subscriber, String text) {
        subscriber.onSubscribe(new Flow.Subscription() {
            @Override
            public void request(long n) {
                subscriber.onNext(ModelChunk.builder().content(text).done(true).finishReason("stop").build());
                subscriber.onComplete();
            }

            @Override
            public void cancel() {}
        });
    }

    private static Flow.Subscription idleSubscription(AtomicBoolean cancelled, CountDownLatch requested) {
        return new Flow.Subscription() {
            @Override
            public void request(long n) { requested.countDown(); }

            @Override
            public void cancel() { cancelled.set(true); }
        };
    }
}
