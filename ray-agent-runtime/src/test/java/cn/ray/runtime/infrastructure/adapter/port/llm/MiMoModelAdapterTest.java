package cn.ray.runtime.infrastructure.adapter.port.llm;

import cn.ray.domain.agent.model.valobj.ModelConfig;
import cn.ray.domain.agent.model.exception.ModelProviderException;

import cn.ray.domain.agent.model.message.ModelChunk;
import cn.ray.domain.agent.model.message.ModelMessage;
import cn.ray.application.usage.service.UsageCapturingModelPort;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * MiMoModelAdapter SSE 协议解析的特征测试（审计遗留盲区补齐）。
 *
 * 用本地 HttpServer 桩返回真实 OpenAI 兼容 SSE 帧，验证三类解析行为：
 * 内容增量透传 + usage 帧 + finish_reason 回传；增量 tool_calls 按 index 聚合；
 * 非 200 响应以异常收尾。全部走真实 HTTP，不打桩适配器内部。
 */
class MiMoModelAdapterTest {

    private HttpServer server;
    private MiMoModelAdapter adapter;

    private volatile String responseBody = "";
    private volatile int responseStatus = 200;
    private final AtomicReference<String> requestBody = new AtomicReference<>();

    @Test void visionMessagesAreSentAsTextAndImagePartsOverHttp() throws Exception {
        responseBody = "{\"choices\":[{\"message\":{\"content\":\"识别完成\"}}]}";
        String image = "data:image/png;base64,aGVsbG8=";
        assertEquals("识别完成", adapter.generate(ModelConfig.builder().build(), List.of(ModelMessage.builder()
                .role("user").content("请识别题目").imageUrls(List.of(image)).build())));
        var content = new com.fasterxml.jackson.databind.ObjectMapper().readTree(requestBody.get()).path("messages").get(0).path("content");
        assertEquals("text", content.get(0).path("type").asText());
        assertEquals("请识别题目", content.get(0).path("text").asText());
        assertEquals("image_url", content.get(1).path("type").asText());
        assertEquals(image, content.get(1).path("image_url").path("url").asText());
    }

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] body = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(responseStatus, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();

        adapter = new MiMoModelAdapter();
        setField("apiUrl", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions");
        setField("apiKey", "test-key");
        setField("defaultModel", "test-model");
        setField("allowPrivateEndpoints", true);
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private void setField(String name, Object value) throws Exception {
        var field = MiMoModelAdapter.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(adapter, value);
    }

    private record Collected(List<String> contents, List<ModelChunk> chunks,
                             List<Throwable> errors, CountDownLatch done) {
    }

    private Collected subscribeAndCollect(MiMoModelAdapter target) throws InterruptedException {
        return subscribeAndCollect(target, cn.ray.domain.agent.model.valobj.ModelConfig.builder().build());
    }

    private Collected subscribeAndCollect(MiMoModelAdapter target,
                                           cn.ray.domain.agent.model.valobj.ModelConfig config)
            throws InterruptedException {
        List<String> contents = new CopyOnWriteArrayList<>();
        List<ModelChunk> chunks = new CopyOnWriteArrayList<>();
        List<Throwable> errors = new CopyOnWriteArrayList<>();
        CountDownLatch done = new CountDownLatch(1);
        target.stream(config, List.of()).subscribe(new java.util.concurrent.Flow.Subscriber<>() {
                    @Override
                    public void onSubscribe(java.util.concurrent.Flow.Subscription s) {
                        s.request(Long.MAX_VALUE);
                    }

                    @Override
                    public void onNext(ModelChunk chunk) {
                        chunks.add(chunk);
                        if (chunk.getContent() != null) {
                            contents.add(chunk.getContent());
                        }
                    }

                    @Override
                    public void onError(Throwable t) {
                        errors.add(t);
                        done.countDown();
                    }

                    @Override
                    public void onComplete() {
                        done.countDown();
                    }
                });
        assertTrue(done.await(10, TimeUnit.SECONDS), "10s 内流未结束");
        return new Collected(contents, chunks, errors, done);
    }

    @Test
    void stream_parsesContentUsageAndFinishReason() throws Exception {
        responseBody = """
                data: {"choices":[{"delta":{"content":"Hello"}}]}

                data: {"choices":[{"delta":{"content":" world"}}]}

                data: {"choices":[{"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15}}

                data: [DONE]

                """;

        Collected c = subscribeAndCollect(adapter);

        assertTrue(c.errors().isEmpty(), () -> "意外异常: " + c.errors());
        assertEquals("Hello world", String.join("", c.contents()));
        ModelChunk doneChunk = c.chunks().get(c.chunks().size() - 1);
        assertTrue(doneChunk.isDone());
        assertEquals("stop", doneChunk.getFinishReason());
        ModelChunk usageChunk = c.chunks().stream()
                .filter(ch -> ch.getUsage() != null).findFirst().orElseThrow();
        assertEquals(15, usageChunk.getUsage().getTotalTokens());
    }

    @Test
    void fastDeepSeekRequestsDisableThinkingWhileDefaultAndUnknownModelsStayCompatible() throws Exception {
        responseBody = "data: {\"choices\":[{\"delta\":{\"content\":\"2\"}}]}\n\ndata: [DONE]\n\n";
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        for (String model : List.of("deepseekv4.1flash", "deepseek-flash", "unknown-model")) {
            var collected = subscribeAndCollect(adapter, cn.ray.domain.agent.model.valobj.ModelConfig.builder()
                    .model(model).fastReply(true).build());
            assertTrue(collected.errors().isEmpty());
            var body = json.readTree(requestBody.get());
            assertEquals(model.startsWith("deepseek"), body.has("thinking"));
            if (body.has("thinking")) assertEquals("disabled", body.at("/thinking/type").asText());
        }
        subscribeAndCollect(adapter, cn.ray.domain.agent.model.valobj.ModelConfig.builder().model("deepseek-flash").build());
        assertFalse(json.readTree(requestBody.get()).has("thinking"));
        setField("fastThinkingProtocol", "none");
        subscribeAndCollect(adapter, cn.ray.domain.agent.model.valobj.ModelConfig.builder().model("deepseek-flash").fastReply(true).build());
        assertFalse(json.readTree(requestBody.get()).has("thinking"));
    }

    @Test
    void reasoningSignalsThinkingOnceWithoutPuttingReasoningInAnswer() throws Exception {
        responseBody = """
                data: {"choices":[{"delta":{"reasoning_content":"不作为答案展示的推理"}}]}

                data: {"choices":[{"delta":{"reasoning_content":"后续推理"}}]}

                data: {"choices":[{"delta":{"content":"答案"}}]}

                data: [DONE]

                """;
        Collected c = subscribeAndCollect(adapter);
        assertTrue(c.errors().isEmpty());
        assertEquals("答案", String.join("", c.contents()));
        assertEquals(List.of("thinking", "answering"), c.chunks().stream()
                .map(ModelChunk::getPhase).filter(java.util.Objects::nonNull).toList());
    }

    @Test
    void stream_aggregatesIncrementalToolCallsByIndex() throws Exception {
        responseBody = """
                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","function":{"name":"web_search","arguments":"{\\"que"}}]}}]}

                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"ry\\":\\"Java\\"}"}}]}}]}

                data: [DONE]

                """;

        Collected c = subscribeAndCollect(adapter);

        assertTrue(c.errors().isEmpty(), () -> "意外异常: " + c.errors());
        List<ModelChunk> withCalls = c.chunks().stream()
                .filter(ch -> ch.getToolCalls() != null && !ch.getToolCalls().isEmpty()).toList();
        assertEquals(1, withCalls.size(), "增量片段必须聚合成一次完整工具调用");
        var call = withCalls.get(0).getToolCalls().get(0);
        assertEquals("call_1", call.getId());
        assertEquals("web_search", call.getName());
        assertEquals("{\"query\":\"Java\"}", call.getArguments());
    }

    @Test
    void stream_prefersRequestLevelBaseUrlOverGlobal() throws Exception {
        // BYOK 核心行为：同一适配器，请求级 baseUrl 覆写必须真正生效
        HttpServer serverB = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        final String[] hitBy = {"" + "none"};
        serverB.createContext("/v1/chat/completions", exchange -> {
            hitBy[0] = "B";
            byte[] body = """
                    data: {"choices":[{"delta":{"content":"from-B"}}]}

                    data: [DONE]

                    """
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        serverB.start();
        try {
            Collected c = subscribeAndCollect(adapterWithBaseUrl(
                    "http://127.0.0.1:" + serverB.getAddress().getPort() + "/v1/chat/completions"));
            assertEquals("from-B", String.join("", c.contents()));
            assertEquals("B", hitBy[0], "请求必须打到覆写后的 URL");
        } finally {
            serverB.stop(0);
        }
    }

    /** 独立适配器实例：默认 url 指向 setUp 里的 server，请求级覆写指向指定地址 */
    private MiMoModelAdapter adapterWithBaseUrl(String overrideUrl) throws Exception {
        // 覆写通过 ModelConfig 传入
        MiMoModelAdapter target = new MiMoModelAdapter() {
            @Override
            public java.util.concurrent.Flow.Publisher<ModelChunk> stream(
                    cn.ray.domain.agent.model.valobj.ModelConfig config, List<ModelMessage> messages) {
                config.setBaseUrl(overrideUrl);
                config.setApiKey("override-key");
                config.setModel("override-model");
                return super.stream(config, messages);
            }
        };
        setAdapterField(target, "allowPrivateEndpoints", true);
        return target;
    }

    @Test
    void stream_rejectsMissingModelBeforeHttpRequest() throws Exception {
        setField("defaultModel", "");
        var config = cn.ray.domain.agent.model.valobj.ModelConfig.builder()
                .baseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1")
                .apiKey("test-key")
                .build();

        Collected c = subscribeAndCollect(adapter, config);

        assertEquals(1, c.errors().size());
        assertTrue(c.errors().get(0).getMessage().contains("模型名"));
    }

    @Test
    void cancelClosesActiveHttpResponseThroughUsageDecorator() throws Exception {
        HttpServer slowServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        CountDownLatch disconnected = new CountDownLatch(1);
        slowServer.createContext("/v1/chat/completions", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write("data: {\"choices\":[{\"delta\":{\"content\":\"first\"}}]}\n\n"
                        .getBytes(StandardCharsets.UTF_8));
                out.flush();
                byte[] keepAlive = (":" + "x".repeat(64 * 1024) + "\n\n")
                        .getBytes(StandardCharsets.UTF_8);
                while (true) {
                    out.write(keepAlive);
                    out.flush();
                }
            } catch (java.io.IOException expectedClientDisconnect) {
                disconnected.countDown();
            }
        });
        slowServer.start();
        try {
            MiMoModelAdapter target = new MiMoModelAdapter();
            setAdapterField(target, "apiUrl", "");
            setAdapterField(target, "apiKey", "");
            setAdapterField(target, "defaultModel", "");
            setAdapterField(target, "allowPrivateEndpoints", true);
            var config = cn.ray.domain.agent.model.valobj.ModelConfig.builder()
                    .baseUrl("http://127.0.0.1:" + slowServer.getAddress().getPort() + "/v1")
                    .apiKey("test-key")
                    .model("test-model")
                    .build();
            CountDownLatch firstChunk = new CountDownLatch(1);
            AtomicReference<java.util.concurrent.Flow.Subscription> subscription = new AtomicReference<>();

            new UsageCapturingModelPort(target).stream(config, List.of())
                    .subscribe(new java.util.concurrent.Flow.Subscriber<>() {
                        @Override public void onSubscribe(java.util.concurrent.Flow.Subscription s) {
                            subscription.set(s);
                            s.request(Long.MAX_VALUE);
                        }
                        @Override public void onNext(ModelChunk item) {
                            if (item.getContent() != null) {
                                subscription.get().cancel();
                                firstChunk.countDown();
                            }
                        }
                        @Override public void onError(Throwable throwable) { }
                        @Override public void onComplete() { }
                    });

            assertTrue(firstChunk.await(5, TimeUnit.SECONDS), "应先收到首个流式片段");
            assertTrue(disconnected.await(5, TimeUnit.SECONDS),
                    "取消订阅后应关闭底层 HTTP 响应连接");
        } finally {
            slowServer.stop(0);
        }
    }

    private static void setAdapterField(MiMoModelAdapter target, String name, Object value) throws Exception {
        var field = MiMoModelAdapter.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    @Test
    void stream_non200SurfacesError() throws Exception {
        responseStatus = 500;
        responseBody = "server exploded";

        Collected c = subscribeAndCollect(adapter);

        assertEquals(1, c.errors().size());
        assertTrue(c.errors().get(0).getMessage().contains("500"));
    }

    @Test void providerContextErrorsAreTypedWithoutExposingResponseBody() throws Exception {
        responseStatus = 400;
        responseBody = "{\"error\":{\"code\":\"context_length_exceeded\",\"message\":\"private-chat sk-secret-key\"}}";
        var collected = subscribeAndCollect(adapter);
        var failure = assertInstanceOf(ModelProviderException.class, collected.errors().get(0));
        assertTrue(failure.contextLimit());
        assertEquals(400, failure.status());
        assertFalse(failure.toString().contains("private-chat"));
        assertFalse(failure.toString().contains("sk-secret-key"));
        var generated = assertThrows(RuntimeException.class, () -> adapter.generate(ModelConfig.builder().build(), List.of()));
        assertTrue(ModelProviderException.find(generated).contextLimit());
    }

    @Test void ordinaryBadRequestIsNotMisreportedAsContextOverflow() throws Exception {
        responseStatus = 400;
        responseBody = "{\"error\":{\"code\":\"invalid_parameter\",\"message\":\"temperature is invalid\"}}";
        var collected = subscribeAndCollect(adapter);
        assertFalse(assertInstanceOf(ModelProviderException.class, collected.errors().get(0)).contextLimit());
    }

    @Test void errorFramesInsideSuccessfulHttpStreamsAreNotTreatedAsEmptySuccess() throws Exception {
        responseBody = "data: {\"error\":{\"code\":\"context_length_exceeded\"}}\n\n";
        var collected = subscribeAndCollect(adapter);
        assertEquals(1, collected.errors().size());
        assertTrue(assertInstanceOf(ModelProviderException.class, collected.errors().get(0)).contextLimit());
    }

    @Test void stream_parsesCompactSseDataWithoutLeadingSpaceAndFlushesOnEof() throws Exception {
        responseBody = "data:{\"choices\":[{\"delta\":{\"content\":\"你好\"}}]}\n"
                + "data:{\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n";
        var collected = subscribeAndCollect(adapter);
        assertTrue(collected.errors().isEmpty(), "兼容无前导空格的 SSE data 帧且 EOF 无 [DONE] 时应正常收尾");
        assertEquals(List.of("你好"), collected.contents());
        assertTrue(collected.chunks().stream().anyMatch(ModelChunk::isDone));
    }
}
