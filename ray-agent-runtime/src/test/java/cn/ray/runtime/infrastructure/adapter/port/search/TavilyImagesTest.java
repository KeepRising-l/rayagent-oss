package cn.ray.runtime.infrastructure.adapter.port.search;

import cn.ray.domain.agent.service.tool.WebSearchTool;
import cn.ray.application.agent.service.AgentChatService;
import cn.ray.application.content.MessageContent;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

class TavilyImagesTest {
    @Test void realHttpImageResultsSurviveToolOutputAndBecomeGallery() throws Exception {
        var json = new ObjectMapper();
        var request = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/search", exchange -> {
            request.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] response = """
                {"results":[{"title":"照片来源","url":"https://example.test/source","content":"说明","images":[{"url":"https://example.test/b.png","description":"图片B"}]}],
                 "images":[{"url":"https://example.test/a.png","description":"图片A"},"https://example.test/c.png",{"url":"javascript:alert(1)"}]}
                """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length); exchange.getResponseBody().write(response); exchange.close();
        });
        server.start();
        try {
            var adapter = new TavilySearchAdapter();
            for (var setting : java.util.Map.of("apiUrl", "http://127.0.0.1:" + server.getAddress().getPort() + "/search", "apiKey", "test").entrySet()) {
                var field = TavilySearchAdapter.class.getDeclaredField(setting.getKey()); field.setAccessible(true); field.set(adapter, setting.getValue());
            }
            var result = adapter.search("猫咪图片", 5, true);
            assertTrue(json.readTree(request.get()).path("include_images").asBoolean());
            assertTrue(json.readTree(request.get()).path("include_image_descriptions").asBoolean());
            assertEquals(3, result.images().size());
            var output = json.readTree(new WebSearchTool(adapter).execute("{\"query\":\"猫咪图片\",\"includeImages\":true}", null));
            assertEquals(3, output.path("images").size());
            var answer = new AgentChatService.Prepared(null, null, null, result.results(), result.images()).checkedResponse("找到这些图片。");
            assertTrue(MessageContent.blocks(answer).stream().anyMatch(block -> block.block().path("type").asText().equals("image_gallery")));
            assertFalse(answer.contains("javascript:"));
        } finally { server.stop(0); }
    }
}
