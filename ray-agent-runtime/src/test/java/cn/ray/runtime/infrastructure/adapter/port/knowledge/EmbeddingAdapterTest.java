package cn.ray.runtime.infrastructure.adapter.port.knowledge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class EmbeddingAdapterTest {

    private HttpServer server;
    private final ObjectMapper mapper = new ObjectMapper();
    private final AtomicInteger requestCount = new AtomicInteger();
    private final AtomicInteger totalInputsReceived = new AtomicInteger();

    @BeforeEach
    void setUp() throws Exception {
        requestCount.set(0);
        totalInputsReceived.set(0);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newFixedThreadPool(4));
        server.createContext("/v1/embeddings", exchange -> {
            requestCount.incrementAndGet();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonNode root = mapper.readTree(body);
            JsonNode inputs = root.get("input");
            totalInputsReceived.addAndGet(inputs.size());

            StringBuilder data = new StringBuilder("{\"data\":[");
            for (int i = 0; i < inputs.size(); i++) {
                if (i > 0) data.append(',');
                float val = inputs.get(i).asText().hashCode() % 1000;
                data.append("{\"index\":").append(i).append(",\"embedding\":[").append(val).append("]}");
            }
            data.append("]}");
            byte[] bytes = data.toString().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
    }

    @Test
    void embedBatchDeduplicatesRepeatedTextsAndPreservesMultiBatchOrder() {
        EmbeddingAdapter adapter = new EmbeddingAdapter();
        int port = server.getAddress().getPort();
        ReflectionTestUtils.setField(adapter, "apiUrl", "http://127.0.0.1:" + port + "/v1/embeddings");
        ReflectionTestUtils.setField(adapter, "apiKey", "test-key");
        ReflectionTestUtils.setField(adapter, "model", "BAAI/bge-m3");

        List<String> inputs = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            inputs.add("chunk-" + i);
        }
        // Append duplicates of chunk-0 and chunk-39
        inputs.add("chunk-0");
        inputs.add("chunk-39");

        List<float[]> vectors = adapter.embedBatch(inputs);
        assertEquals(42, vectors.size());
        // Only 40 unique texts should be sent across 2 batches (32 + 8)
        assertEquals(40, totalInputsReceived.get());
        assertEquals(2, requestCount.get());

        // Verify duplicate positions have identical embeddings and order matches
        assertArrayEquals(vectors.get(0), vectors.get(40));
        assertArrayEquals(vectors.get(39), vectors.get(41));
        for (int i = 0; i < 40; i++) {
            float expected = ("chunk-" + i).hashCode() % 1000;
            assertEquals(expected, vectors.get(i)[0], 0.001f);
        }
    }

    @Test
    void fallsBackToLocalNormalized1024VectorWhenRemoteFailsAndLocalFallbackEnabled() {
        EmbeddingAdapter adapter = new EmbeddingAdapter();
        ReflectionTestUtils.setField(adapter, "apiUrl", "http://127.0.0.1:1/v1/embeddings");
        ReflectionTestUtils.setField(adapter, "apiKey", "invalid-key");
        ReflectionTestUtils.setField(adapter, "model", "BAAI/bge-m3");
        ReflectionTestUtils.setField(adapter, "localFallbackEnabled", true);

        List<float[]> vectors = adapter.embedBatch(List.of("Java 后端开发与 AI Agent", "Spring Boot 微服务"));
        assertEquals(2, vectors.size());
        assertEquals(1024, vectors.get(0).length);
        assertEquals(1024, vectors.get(1).length);

        double norm = 0.0;
        for (float v : vectors.get(0)) {
            norm += (double) v * v;
        }
        assertEquals(1.0, norm, 1e-4);
    }

    @Test
    void probeRemoteConnectivity_reportsFailureEvenWhenLocalFallbackEnabled() {
        EmbeddingAdapter adapter = new EmbeddingAdapter();
        ReflectionTestUtils.setField(adapter, "apiUrl", "http://127.0.0.1:1/v1/embeddings");
        ReflectionTestUtils.setField(adapter, "apiKey", "invalid-key");
        ReflectionTestUtils.setField(adapter, "model", "BAAI/bge-m3");
        ReflectionTestUtils.setField(adapter, "localFallbackEnabled", true);

        var probe = adapter.probeRemoteConnectivity();
        assertFalse(probe.remoteOk());
        assertTrue(probe.fallbackActive());
        assertTrue(probe.message().contains("本地"));
    }

    @Test
    void probeRemoteConnectivity_reportsSuccessAgainstLiveEndpoint() {
        EmbeddingAdapter adapter = new EmbeddingAdapter();
        int port = server.getAddress().getPort();
        ReflectionTestUtils.setField(adapter, "apiUrl", "http://127.0.0.1:" + port + "/v1/embeddings");
        ReflectionTestUtils.setField(adapter, "apiKey", "test-key");
        ReflectionTestUtils.setField(adapter, "model", "BAAI/bge-m3");

        var probe = adapter.probeRemoteConnectivity();
        assertTrue(probe.remoteOk());
        assertFalse(probe.fallbackActive());
        assertEquals(1, probe.dimensions());
    }
}
