package cn.ray.agent.client;

import cn.ray.agent.model.LlmMessage;
import cn.ray.agent.service.chat.tool.AgentTool;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class LlmClientStreamTest {

    private HttpServer mockServer;
    private LlmClient llmClient;

    @BeforeEach
    void setUp() throws Exception {
        mockServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        llmClient = new LlmClient();
        ReflectionTestUtils.setField(llmClient, "apiKey", "test-key");
        ReflectionTestUtils.setField(llmClient, "model", "deepseek-chat");
        ReflectionTestUtils.setField(llmClient, "defaultTemperature", 0.5);
        ReflectionTestUtils.setField(llmClient, "maxTokens", 1024);
        ReflectionTestUtils.setField(llmClient, "timeoutSeconds", 10);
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
        String baseUrl = "http://127.0.0.1:" + mockServer.getAddress().getPort();
        ReflectionTestUtils.setField(llmClient, "baseUrl", baseUrl);

        List<String> deltas = new ArrayList<>();
        AgentTool dummyTool = new AgentTool() {
            @Override public String name() { return "web_search"; }
            @Override public String description() { return "search"; }
            @Override public Map<String, Object> parameterSchema() { return Map.of("type", "object"); }
            @Override public ToolResult execute(String argumentsJson) { return ToolResult.textOnly("{}"); }
        };

        LlmClient.StreamResult res = llmClient.streamChat(
                "sys", List.of(LlmMessage.user("查一下")), List.of(dummyTool),
                deltas::add, new AtomicBoolean(false));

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
        ReflectionTestUtils.setField(llmClient, "baseUrl", "http://127.0.0.1:" + mockServer.getAddress().getPort());

        AtomicBoolean cancelled = new AtomicBoolean(false);
        List<String> deltas = new ArrayList<>();
        LlmClient.StreamResult res = llmClient.streamChat(
                "sys", List.of(LlmMessage.user("你好")), List.of(),
                delta -> {
                    deltas.add(delta);
                    cancelled.set(true);
                },
                cancelled);

        assertEquals("第一段", res.content());
        assertEquals(1, deltas.size());
    }
}
