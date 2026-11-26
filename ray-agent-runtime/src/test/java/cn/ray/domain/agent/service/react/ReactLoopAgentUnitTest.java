package cn.ray.domain.agent.service.react;

import cn.ray.domain.agent.model.message.ChatMessage;
import cn.ray.domain.agent.service.tool.InMemoryToolRegistry;

import cn.ray.domain.agent.model.valobj.AgentOptions;
import cn.ray.domain.agent.model.message.ModelChunk;
import cn.ray.domain.agent.model.valobj.ModelConfig;
import cn.ray.domain.agent.model.message.ModelMessage;
import cn.ray.domain.agent.model.valobj.ToolContext;
import cn.ray.domain.agent.adapter.port.ModelPort;
import cn.ray.domain.agent.service.tool.Tool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.SubmissionPublisher;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * ReactLoopAgent（ReAct 内核）单元特征测试（审计遗留盲区补齐）。
 *
 * 用脚本化 ModelPort 驱动真实循环，覆盖两条关键路径：
 * 工具调用回合（assistant(tool_calls) → tool → 最终回答）；
 * max_tokens 截断续写（finish_reason=length 自动追加「请继续」再走一步）。
 * 区别于 app 模块需真实 API 的手动联调 ReactLoopTest。
 */
class ReactLoopAgentUnitTest {

    @Test
    void toolsRunConcurrentlyButNotificationsAndHistoryKeepTheOriginalOrder() throws Exception {
        long serialStart = System.nanoTime();
        Thread.sleep(700);
        Thread.sleep(500);
        long serialNanos = System.nanoTime() - serialStart;
        var entered = new CountDownLatch(2);
        var notifications = new CopyOnWriteArrayList<String>();
        var completionOrder = new CopyOnWriteArrayList<String>();
        var registry = new InMemoryToolRegistry();
        registry.register(testTool("slow", () -> {
            assertEquals(List.of("slow", "fast"), notifications);
            entered.countDown();
            assertTrue(entered.await(2, TimeUnit.SECONDS), "两个工具必须同时进入");
            Thread.sleep(700);
            completionOrder.add("slow");
            return "慢工具结果";
        }));
        registry.register(testTool("fast", () -> {
            assertEquals(List.of("slow", "fast"), notifications);
            entered.countDown();
            assertTrue(entered.await(2, TimeUnit.SECONDS), "两个工具必须同时进入");
            Thread.sleep(500);
            completionOrder.add("fast");
            return "快工具结果";
        }));
        var port = new ScriptedModelPort();
        port.enqueue(ModelChunk.builder().toolCalls(List.of(toolCall("first", "slow"), toolCall("second", "fast"))).build());
        port.enqueue(chunk("汇总回答", "stop"));
        ExecutorService turns = Executors.newSingleThreadExecutor();
        try (var agent = new ReactLoopAgent("parallel", AgentOptions.builder().build(), 1L, port, registry,
                turns, Duration.ofSeconds(3), Duration.ofSeconds(3))) {
            agent.setStreamToolCallSink(call -> notifications.add(call.getName()));
            long parallelStart = System.nanoTime();
            assertEquals("汇总回答", agent.send("并行执行").get(4, TimeUnit.SECONDS));
            long parallelNanos = System.nanoTime() - parallelStart;
            assertTrue(parallelNanos < serialNanos * .8,
                    () -> "并行耗时 " + TimeUnit.NANOSECONDS.toMillis(parallelNanos)
                            + "ms，串行耗时 " + TimeUnit.NANOSECONDS.toMillis(serialNanos) + "ms");
            assertEquals(List.of("fast", "slow"), completionOrder);
            var history = agent.getHistory().stream().filter(message -> "tool".equals(message.getRole())).toList();
            assertEquals(List.of("first", "second"), history.stream().map(ChatMessage::getToolCallId).toList());
            assertEquals(List.of("慢工具结果", "快工具结果"), history.stream().map(ChatMessage::getContent).toList());
            assertEquals(List.of("first", "second"), port.streamCalls.get(1).stream()
                    .filter(message -> "tool".equals(message.getRole())).map(ModelMessage::getToolCallId).toList());
        } finally { turns.shutdownNow(); }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void toolTimeoutReturnsAnErrorWhileOtherToolsAndTheFinalAnswerContinue(boolean multiple) throws Exception {
        var entered = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var exited = new CountDownLatch(1);
        var quickCalls = new AtomicInteger();
        var registry = new InMemoryToolRegistry();
        registry.register(testTool("slow", () -> {
            entered.countDown();
            try {
                // 模拟无法立即停止的外部调用，超时后仍返回的文本不得覆盖错误结果。
                while (release.getCount() > 0) {
                    try { release.await(); }
                    catch (InterruptedException cancelled) { interrupted.countDown(); }
                }
                return "迟到工具结果";
            } finally { exited.countDown(); }
        }));
        registry.register(testTool("fast", () -> { quickCalls.incrementAndGet(); return "正常结果"; }));
        var calls = new ArrayList<ChatMessage.ToolCall>();
        calls.add(toolCall("slow_id", "slow"));
        if (multiple) calls.add(toolCall("fast_id", "fast"));
        var port = new ScriptedModelPort();
        port.enqueue(ModelChunk.builder().toolCalls(calls).build());
        port.enqueue(chunk("最终回答", "stop"));
        try (var agent = new ReactLoopAgent("timeout", AgentOptions.builder().build(), 1L, port, registry,
                Runnable::run, Duration.ofSeconds(2), Duration.ofMillis(200))) {
            try {
                assertEquals("最终回答", agent.send("工具超时测试").get(2, TimeUnit.SECONDS));
                assertTrue(entered.await(1, TimeUnit.SECONDS));
                assertTrue(interrupted.await(1, TimeUnit.SECONDS), "超时应尝试中断工具线程");
                assertEquals(1, release.getCount(), "调用方结束时外部工具仍未返回");
                assertEquals(multiple ? 1 : 0, quickCalls.get());
                var results = port.streamCalls.get(1).stream().filter(message -> "tool".equals(message.getRole())).toList();
                assertEquals("slow_id", results.get(0).getToolCallId());
                assertEquals("工具执行超时: slow", results.get(0).getContent());
                if (multiple) {
                    assertEquals("fast_id", results.get(1).getToolCallId());
                    assertEquals("正常结果", results.get(1).getContent());
                }
                var frozen = agent.getHistory();
                release.countDown();
                assertTrue(exited.await(1, TimeUnit.SECONDS));
                assertEquals(frozen, agent.getHistory());
                assertEquals(2, port.streamCalls.size());
            } finally { release.countDown(); }
        }
    }

    @Test
    void cancellationInterruptsAllActiveToolsWithoutContinuingTheModel() throws Exception {
        var entered = new CountDownLatch(2);
        var interrupted = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var registry = new InMemoryToolRegistry();
        for (String name : List.of("one", "two")) registry.register(testTool(name, () -> {
            entered.countDown();
            try { release.await(); }
            catch (InterruptedException cancelled) { interrupted.countDown(); throw cancelled; }
            return "不应写入";
        }));
        var port = new ScriptedModelPort();
        port.enqueue(ModelChunk.builder().toolCalls(List.of(toolCall("one_id", "one"), toolCall("two_id", "two"))).build());
        try (var agent = new ReactLoopAgent("cancel-tools", AgentOptions.builder().build(), 1L, port, registry)) {
            try {
                var result = agent.send("取消并行工具");
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                agent.cancel();
                assertEquals("对话已被中止", result.get(1, TimeUnit.SECONDS));
                assertTrue(interrupted.await(1, TimeUnit.SECONDS));
                assertEquals(1, port.streamCalls.size());
                assertTrue(agent.getHistory().stream().noneMatch(message -> "tool".equals(message.getRole())));
            } finally { release.countDown(); }
        }
    }

    private static ChatMessage.ToolCall toolCall(String id, String name) {
        return ChatMessage.ToolCall.builder().id(id).name(name).arguments("{}").build();
    }

    private static Tool testTool(String name, Callable<String> action) {
        return new Tool() {
            public String name() { return name; }
            public String description() { return "并发测试工具"; }
            public Map<String, Object> parameterSchema() { return Map.of("type", "object"); }
            public String execute(String arguments, ToolContext context) {
                try { return action.call(); }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new java.util.concurrent.CancellationException("测试工具被取消");
                } catch (Exception failure) { throw new IllegalStateException(failure); }
            }
        };
    }

    @Test void localAndProviderContextLimitsRemainDistinguishable() throws Exception {
        var port = org.mockito.Mockito.mock(ModelPort.class);
        org.mockito.Mockito.when(port.stream(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyList()))
                .thenThrow(new cn.ray.domain.agent.model.exception.ModelProviderException(400, true));
        try (var agent = agent(port, new RecordingTool())) {
            assertTrue(agent.send("短问题").get(5, TimeUnit.SECONDS).contains("模型供应商提示上下文超限"));
        }
        org.mockito.Mockito.clearInvocations(port);
        try (var agent = agent(port, new RecordingTool())) {
            assertTrue(agent.send("长".repeat(17000)).get(5, TimeUnit.SECONDS).contains("本地估算"));
        }
        org.mockito.Mockito.verifyNoInteractions(port);
    }

    /** 脚本化模型端口：每次 stream() 消耗一段预置 chunk 序列，并记录调用入参 */
    private static final class ScriptedModelPort implements ModelPort {
        private final Deque<List<ModelChunk>> scripts = new ArrayDeque<>();
        final List<List<ModelMessage>> streamCalls = new CopyOnWriteArrayList<>();

        void enqueue(ModelChunk... chunks) {
            scripts.add(List.of(chunks));
        }

        @Override
        public java.util.concurrent.Flow.Publisher<ModelChunk> stream(
                ModelConfig config, List<ModelMessage> messages) {
            streamCalls.add(new ArrayList<>(messages));
            List<ModelChunk> script = scripts.poll();
            assertNotNull(script, "模型被调用的次数超过脚本数");
            // 同步投递：request() 内发完并 onComplete。SubmissionPublisher 在无订阅者
            // 时 submit 的条目会被丢弃，不能用它做「先备货后订阅」的脚本桩
            return subscriber -> subscriber.onSubscribe(new java.util.concurrent.Flow.Subscription() {
                @Override
                public void request(long n) {
                    for (ModelChunk c : script) {
                        subscriber.onNext(c);
                    }
                    subscriber.onComplete();
                }

                @Override
                public void cancel() {
                }
            });
        }

        @Override
        public String generate(ModelConfig config, List<ModelMessage> messages) {
            throw new UnsupportedOperationException("本测试不涉及 generate");
        }
    }

    /** 记录型假工具：回固定 JSON，记录收到的 arguments */
    private static final class RecordingTool implements Tool {
        final List<String> executedArguments = new CopyOnWriteArrayList<>();

        @Override
        public String name() {
            return "fake_search";
        }

        @Override
        public String description() {
            return "测试工具";
        }

        @Override
        public Map<String, Object> parameterSchema() {
            return Map.of("type", "object");
        }

        @Override
        public String execute(String arguments, ToolContext context) {
            executedArguments.add(arguments);
            return "{\"ok\":true}";
        }
    }

    private static ModelChunk chunk(String content, String finishReason) {
        return ModelChunk.builder().content(content).done(true).finishReason(finishReason).build();
    }

    private static ReactLoopAgent agent(ModelPort port, Tool tool) {
        InMemoryToolRegistry registry = new InMemoryToolRegistry();
        registry.register(tool);
        return new ReactLoopAgent("test", AgentOptions.builder()
                .systemPrompt("test").temperature(0.1).maxTokens(100).build(),
                1L, port, registry);
    }

    @Test
    void toolCallRoundTripFeedsResultBackThenAnswers() throws Exception {
        ScriptedModelPort port = new ScriptedModelPort();
        RecordingTool tool = new RecordingTool();
        port.enqueue(ModelChunk.builder()
                .done(false).finishReason("tool_calls")
                .toolCalls(List.of(cn.ray.domain.agent.model.message.ChatMessage.ToolCall.builder()
                        .id("call_1").name("fake_search")
                        .arguments("{\"query\":\"Java\"}").build()))
                .build());
        port.enqueue(chunk("最终答案", "stop"));

        String response = agent(port, tool).send("问个问题").get(30, TimeUnit.SECONDS);

        assertEquals("最终答案", response);
        assertEquals(List.of("{\"query\":\"Java\"}"), tool.executedArguments);

        // 第二次模型调用必须把工具结果按 OpenAI 协议喂回去（tool 消息 + tool_call_id）
        List<ModelMessage> secondCall = port.streamCalls.get(1);
        ModelMessage toolMessage = secondCall.stream()
                .filter(m -> "tool".equals(m.getRole())).findFirst().orElseThrow();
        assertEquals("{\"ok\":true}", toolMessage.getContent());
        assertEquals("call_1", toolMessage.getToolCallId());
    }

    @Test
    void maxTokensTruncationTriggersContinuationPrompt() throws Exception {
        ScriptedModelPort port = new ScriptedModelPort();
        port.enqueue(chunk("被截断的一半", "length"));
        port.enqueue(chunk("，余下的一半", "stop"));

        String response = agent(port, new RecordingTool()).send("长问题").get(30, TimeUnit.SECONDS);

        assertEquals("被截断的一半，余下的一半", response);
        // 第二次模型调用的最后一条消息是自动追加的续写提示
        List<ModelMessage> secondCall = port.streamCalls.get(1);
        ModelMessage last = secondCall.get(secondCall.size() - 1);
        assertEquals("user", last.getRole());
        assertTrue(last.getContent().contains("请继续"), () -> "缺少续写提示: " + last.getContent());
    }

    @Test
    void streamedTextMatchesTheReturnedTextAcrossToolSteps() throws Exception {
        ScriptedModelPort port = new ScriptedModelPort();
        port.enqueue(ModelChunk.builder().content("先查资料。")
                .toolCalls(List.of(cn.ray.domain.agent.model.message.ChatMessage.ToolCall.builder()
                        .id("call_1").name("fake_search").arguments("{}").build())).build());
        port.enqueue(chunk("这是答案。", "stop"));
        ReactLoopAgent agent = agent(port, new RecordingTool());
        StringBuilder streamed = new StringBuilder();
        agent.setStreamDeltaSink(streamed::append);

        String response = agent.send("问题").get(5, TimeUnit.SECONDS);

        assertEquals("先查资料。\n\n这是答案。", response);
        assertEquals(streamed.toString(), response);
    }

    @Test
    void scalingToolPoolPreventsQueueStarvationTimeoutUnderBurstToolCalls() throws Exception {
        Tool slowIoTool = new Tool() {
            @Override public String name() { return "io_probe"; }
            @Override public String description() { return "模拟并发 I/O 工具"; }
            @Override public java.util.Map<String, Object> parameterSchema() { return java.util.Map.of("type", "object"); }
            @Override public String execute(String arguments, cn.ray.domain.agent.model.valobj.ToolContext context) {
                try { Thread.sleep(150); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new RuntimeException(e); }
                return "ok";
            }
        };
        List<cn.ray.domain.agent.model.message.ChatMessage.ToolCall> sixCalls = java.util.stream.IntStream.range(0, 6)
                .mapToObj(i -> cn.ray.domain.agent.model.message.ChatMessage.ToolCall.builder()
                        .id("c_" + i).name("io_probe").arguments("{}").build())
                .toList();

        var legacyPool = new java.util.concurrent.ThreadPoolExecutor(
                2, 8, 60L, TimeUnit.SECONDS, new java.util.concurrent.LinkedBlockingQueue<>(64),
                r -> { Thread t = new Thread(r, "legacy-agent-tool"); t.setDaemon(true); return t; });
        var scalingPool = new ScalingThreadPoolExecutor(
                2, 8, 60L, TimeUnit.SECONDS, 64,
                r -> { Thread t = new Thread(r, "scaling-agent-tool"); t.setDaemon(true); return t; });
        try {
            InMemoryToolRegistry registry = new InMemoryToolRegistry();
            registry.register(slowIoTool);
            AgentOptions opts = AgentOptions.builder().systemPrompt("test").maxTokens(100).build();

            ScriptedModelPort legacyModel = new ScriptedModelPort();
            legacyModel.enqueue(ModelChunk.builder().toolCalls(sixCalls).done(true).build());
            legacyModel.enqueue(chunk("汇总完成", "stop"));
            try (var legacyAgent = new ReactLoopAgent("legacy", opts, 1L, legacyModel, registry,
                    Runnable::run, legacyPool, java.time.Duration.ofSeconds(5), java.time.Duration.ofMillis(260))) {
                legacyAgent.send("并发探测").get(5, TimeUnit.SECONDS);
                boolean hadQueueTimeout = legacyModel.streamCalls.get(1).stream()
                        .anyMatch(m -> "tool".equals(m.getRole()) && m.getContent().contains("工具执行超时"));
                assertTrue(hadQueueTimeout, "旧队列优先线程池在 6 并发工具下因排队触发假超时");
            }

            ScriptedModelPort scalingModel = new ScriptedModelPort();
            scalingModel.enqueue(ModelChunk.builder().toolCalls(sixCalls).done(true).build());
            scalingModel.enqueue(chunk("汇总完成", "stop"));
            try (var scalingAgent = new ReactLoopAgent("scaling", opts, 1L, scalingModel, registry,
                    Runnable::run, scalingPool, java.time.Duration.ofSeconds(5), java.time.Duration.ofMillis(260))) {
                assertEquals("汇总完成", scalingAgent.send("并发探测").get(5, TimeUnit.SECONDS));
                long okCount = scalingModel.streamCalls.get(1).stream()
                        .filter(m -> "tool".equals(m.getRole()) && "ok".equals(m.getContent()))
                        .count();
                assertEquals(6, okCount, "先扩容线程池应让全部 6 个并发工具在单波内成功返回");
            }
        } finally {
            legacyPool.shutdownNow();
            scalingPool.shutdownNow();
        }
    }

    @Test
    void tokenContinuationsHaveAnUpperBoundAndKeepAllGeneratedParts() throws Exception {
        ScriptedModelPort port = new ScriptedModelPort();
        for (int i = 0; i < 5; i++) port.enqueue(chunk("片段", "length"));

        String response = agent(port, new RecordingTool()).send("长问题").get(5, TimeUnit.SECONDS);

        assertEquals("片段".repeat(5), response);
        assertEquals(5, port.streamCalls.size());
    }

    @Test
    void cancellationFromToolNotificationPreventsToolExecution() throws Exception {
        ScriptedModelPort port = new ScriptedModelPort();
        RecordingTool tool = new RecordingTool();
        port.enqueue(ModelChunk.builder().toolCalls(List.of(
                cn.ray.domain.agent.model.message.ChatMessage.ToolCall.builder()
                        .id("call_1").name("fake_search").arguments("{}").build())).build());
        ReactLoopAgent agent = agent(port, tool);
        agent.setStreamToolCallSink(call -> agent.cancel());

        assertEquals("对话已被中止", agent.send("问题").get(5, TimeUnit.SECONDS));
        assertTrue(tool.executedArguments.isEmpty());
        assertEquals(1, port.streamCalls.size());
    }

    @Test
    void repeatedToolCallsStopAtTheConfiguredStepLimit() throws Exception {
        ScriptedModelPort port = new ScriptedModelPort();
        RecordingTool tool = new RecordingTool();
        for (int i = 0; i < 2; i++) {
            port.enqueue(ModelChunk.builder().toolCalls(List.of(
                    cn.ray.domain.agent.model.message.ChatMessage.ToolCall.builder()
                            .id("call_" + i).name("fake_search").arguments("{}").build())).build());
        }
        InMemoryToolRegistry registry = new InMemoryToolRegistry();
        registry.register(tool);
        ReactLoopAgent agent = new ReactLoopAgent("limited",
                AgentOptions.builder().maxStepsPerTurn(2).build(), 1L, port, registry);

        agent.send("反复使用工具").get(5, TimeUnit.SECONDS);

        assertEquals(2, port.streamCalls.size());
        assertEquals(2, tool.executedArguments.size());
    }

    @Test
    void unknownToolIsReturnedAsAnAssociatedToolResult() throws Exception {
        ScriptedModelPort port = new ScriptedModelPort();
        port.enqueue(ModelChunk.builder().toolCalls(List.of(
                cn.ray.domain.agent.model.message.ChatMessage.ToolCall.builder()
                        .id("missing_1").name("missing_tool").arguments("{}").build())).build());
        port.enqueue(chunk("无法使用该工具", "stop"));

        assertEquals("无法使用该工具", agent(port, new RecordingTool()).send("问题").get(5, TimeUnit.SECONDS));

        ModelMessage result = port.streamCalls.get(1).stream()
                .filter(message -> "tool".equals(message.getRole())).findFirst().orElseThrow();
        assertEquals("missing_1", result.getToolCallId());
        assertTrue(result.getContent().contains("不存在"));
    }

    @Test
    void upstreamAuthenticationErrorIsReturnedWithConcreteMessage() throws Exception {
        ModelPort port = new ModelPort() {
            @Override
            public java.util.concurrent.Flow.Publisher<ModelChunk> stream(
                    ModelConfig config, List<ModelMessage> messages) {
                return subscriber -> subscriber.onSubscribe(new java.util.concurrent.Flow.Subscription() {
                    @Override
                    public void request(long n) {
                        subscriber.onError(new IllegalStateException(
                                "模型服务返回 401: {\"message\":\"invalid api key\"}"));
                    }

                    @Override
                    public void cancel() {
                    }
                });
            }

            @Override
            public String generate(ModelConfig config, List<ModelMessage> messages) {
                throw new UnsupportedOperationException("本测试不涉及 generate");
            }
        };

        String response = agent(port, new RecordingTool()).send("测试认证失败").get(30, TimeUnit.SECONDS);

        assertTrue(response.contains("HTTP 401"), () -> "缺少 HTTP 状态码: " + response);
        assertTrue(response.contains("API Key 无效"), () -> "缺少认证提示: " + response);
    }

    @Test
    void cancelPropagatesToActiveModelSubscription() throws Exception {
        CountDownLatch subscribed = new CountDownLatch(1);
        AtomicBoolean upstreamCancelled = new AtomicBoolean(false);
        ModelPort port = new ModelPort() {
            @Override
            public java.util.concurrent.Flow.Publisher<ModelChunk> stream(
                    ModelConfig config, List<ModelMessage> messages) {
                return subscriber -> subscriber.onSubscribe(new java.util.concurrent.Flow.Subscription() {
                    @Override
                    public void request(long n) {
                        subscribed.countDown();
                    }

                    @Override
                    public void cancel() {
                        upstreamCancelled.set(true);
                    }
                });
            }

            @Override
            public String generate(ModelConfig config, List<ModelMessage> messages) {
                throw new UnsupportedOperationException("本测试不涉及 generate");
            }
        };

        ReactLoopAgent agent = agent(port, new RecordingTool());
        CompletableFuture<String> response = agent.send("取消测试");
        assertTrue(subscribed.await(5, TimeUnit.SECONDS), "模型订阅没有建立");

        agent.cancel();

        assertEquals("对话已被中止", response.get(5, TimeUnit.SECONDS));
        assertTrue(upstreamCancelled.get(), "取消 Agent 必须向上游 Flow.Subscription 传播 cancel()");
        agent.close();
    }
}
