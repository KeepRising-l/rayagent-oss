package cn.ray.agent.client;

import cn.ray.agent.common.BizException;
import cn.ray.agent.common.StreamCancelToken;
import cn.ray.agent.model.LlmMessage;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class LlmClientStreamTest {

    private HttpServer mockServer;

    @BeforeEach
    void setUp() throws Exception {
        mockServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    }

    private LlmClient createClient(int timeoutSeconds) {
        String baseUrl = "http://127.0.0.1:" + mockServer.getAddress().getPort();
        return new LlmClient(baseUrl, "test-key", "deepseek-chat", 0.5, 1024, timeoutSeconds);
    }

    @AfterEach
    void tearDown() {
        if (mockServer != null) {
            mockServer.stop(0);
        }
    }

    @Test
    void mergesFragmentedToolCallArgumentsAndStreamsContent() {
        mockServer.createContext("/v1/chat/completions", exchange -> {
            String ssePayload = String.join("\n\n",
                    "data: {\"choices\":[{\"delta\":{\"content\":\"我先帮你搜索\"}}]}",
                    "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_abc\",\"function\":{\"name\":\"web_search\",\"arguments\":\"{\\\"qu\"}}]}}]}",
                    "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"ery\\\":\\\"Spring Boot\\\"}\"}}]},\"finish_reason\":\"tool_calls\"}]}",
                    "data: [DONE]"
            ) + "\n\n";
            byte[] bytes = ssePayload.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        mockServer.start();
        LlmClient llmClient = createClient(10);

        List<String> deltas = new ArrayList<>();
        LlmClient.ToolSpec dummyTool = new LlmClient.ToolSpec("web_search", "search", Map.of("type", "object"));

        LlmClient.StreamResult res = llmClient.streamChat(
                "sys", List.of(LlmMessage.user("查一下")), List.of(dummyTool),
                deltas::add, new StreamCancelToken());

        assertEquals("我先帮你搜索", res.content());
        assertEquals(List.of("我先帮你搜索"), deltas);
        assertEquals(1, res.toolCalls().size());
        assertEquals("call_abc", res.toolCalls().get(0).getId());
        assertEquals("web_search", res.toolCalls().get(0).getName());
        assertEquals("{\"query\":\"Spring Boot\"}", res.toolCalls().get(0).getArguments());
        assertEquals("tool_calls", res.finishReason());
    }

    @Test
    void stopsReadingImmediatelyWhenCancelledFlagTurnedOn() {
        mockServer.createContext("/v1/chat/completions", exchange -> {
            String ssePayload = String.join("\n\n",
                    "data: {\"choices\":[{\"delta\":{\"content\":\"第一段\"}}]}",
                    "data: {\"choices\":[{\"delta\":{\"content\":\"第二段不应读到\"}}]}",
                    "data: [DONE]"
            ) + "\n\n";
            byte[] bytes = ssePayload.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        mockServer.start();
        LlmClient llmClient = createClient(10);

        StreamCancelToken cancelToken = new StreamCancelToken();
        List<String> deltas = new ArrayList<>();
        LlmClient.StreamResult res = llmClient.streamChat(
                "sys", List.of(LlmMessage.user("你好")), List.of(),
                delta -> {
                    deltas.add(delta);
                    cancelToken.cancel();
                },
                cancelToken);

        assertEquals("第一段", res.content());
        assertEquals(1, deltas.size());
    }

    @Test
    void cancelTokenImmediatelyUnblocksSilentUpstreamHttpStream() throws Exception {
        CountDownLatch serverHoldingSilentStream = new CountDownLatch(1);
        mockServer.createContext("/v1/chat/completions", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write("data: {\"choices\":[{\"delta\":{\"content\":\"先吐一字\"}}]}\n\n".getBytes(StandardCharsets.UTF_8));
                os.flush();
                // 模拟上游大模型进入长时间思考静默期（5s 不返回任何字节），若不主动关 InputStream 将一直阻塞 readLine()
                serverHoldingSilentStream.await(5, TimeUnit.SECONDS);
            } catch (Exception ignored) {
            }
        });
        mockServer.start();
        LlmClient llmClient = createClient(15);

        StreamCancelToken cancelToken = new StreamCancelToken();
        CountDownLatch gotFirstChunk = new CountDownLatch(1);
        long startNs = System.nanoTime();

        CompletableFuture<LlmClient.StreamResult> future = CompletableFuture.supplyAsync(() ->
                llmClient.streamChat(
                        "sys",
                        List.of(LlmMessage.user("长思考问题")),
                        List.of(),
                        delta -> gotFirstChunk.countDown(),
                        cancelToken
                ));

        assertTrue(gotFirstChunk.await(3, TimeUnit.SECONDS), "应先收到首个分片再进入静默卡顿");
        cancelToken.cancel();

        LlmClient.StreamResult result = future.get(2, TimeUnit.SECONDS);
        long elapsedAfterCancelMs = (System.nanoTime() - startNs) / 1_000_000;
        serverHoldingSilentStream.countDown();

        assertEquals("先吐一字", result.content());
        assertEquals("cancelled", result.finishReason());
        assertTrue(elapsedAfterCancelMs < 1500, "主动关闭底层 InputStream 后必须毫秒级唤醒退出 readLine()，实际耗时ms=" + elapsedAfterCancelMs);
    }

    @Test
    void parsesFinalStreamUsageWithEmptyChoicesAndSendsIncludeUsageOption() {
        java.util.concurrent.atomic.AtomicReference<String> capturedBody = new java.util.concurrent.atomic.AtomicReference<>();
        mockServer.createContext("/v1/chat/completions", exchange -> {
            capturedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String ssePayload = String.join("\n\n",
                    "data: {\"choices\":[{\"delta\":{\"content\":\"你好\"}}]}",
                    "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":120,\"completion_tokens\":35,\"total_tokens\":155}}",
                    "data: [DONE]"
            ) + "\n\n";
            byte[] bytes = ssePayload.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        mockServer.start();
        LlmClient llmClient = createClient(10);

        LlmClient.StreamResult res = llmClient.streamChat(
                "sys", List.of(LlmMessage.user("hi")), List.of(), d -> {}, new StreamCancelToken());

        assertTrue(capturedBody.get().contains("\"include_usage\":true"));
        assertNotNull(res.usage());
        assertEquals(120, res.usage().promptTokens());
        assertEquals(35, res.usage().completionTokens());
        assertEquals(155, res.usage().totalTokens());
    }

    @Test
    void throwsReadableErrorWhenReasoningExhaustsMaxTokensWithEmptyContent() {
        mockServer.createContext("/v1/chat/completions", exchange -> {
            String ssePayload = String.join("\n\n",
                    "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"正在思考如何画一个鹈鹕骑自行车的SVG...\"}}]}",
                    "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"length\"}]}",
                    "data: [DONE]"
            ) + "\n\n";
            byte[] bytes = ssePayload.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        mockServer.start();
        LlmClient llmClient = createClient(10);

        BizException ex = assertThrows(BizException.class, () -> llmClient.streamChat(
                "sys", List.of(LlmMessage.user("画一个SVG")), List.of(), d -> {}, new StreamCancelToken()));
        assertTrue(ex.getMessage().contains("思考过程已耗尽"));
    }

    @Test
    void throwsReadableErrorWhenUpstreamSseEmitsErrorFrame() {
        mockServer.createContext("/v1/chat/completions", exchange -> {
            String ssePayload = "data: {\"error\":{\"message\":\"upstream gateway 502\"}}\n\n";
            byte[] bytes = ssePayload.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        mockServer.start();
        LlmClient llmClient = createClient(10);

        BizException ex = assertThrows(BizException.class, () -> llmClient.streamChat(
                "sys", List.of(LlmMessage.user("hi")), List.of(), d -> {}, new StreamCancelToken()));
        assertTrue(ex.getMessage().contains("upstream gateway 502"));
    }
}
