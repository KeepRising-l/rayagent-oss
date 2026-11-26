package cn.ray.domain.agent.service.tool;

import cn.ray.domain.agent.adapter.port.WebSearchPort;
import cn.ray.domain.agent.model.valobj.ToolContext;
import cn.ray.domain.agent.service.react.ContextWindow;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class WebSearchToolTest {
    @Test void resultCountAndTotalBytesAreBoundedWhileSourceUrlsRemainWhole() throws Exception {
        var limit = new AtomicInteger();
        WebSearchPort port = (query, count) -> {
            limit.set(count);
            return java.util.stream.IntStream.range(0, 20).mapToObj(index -> new WebSearchPort.WebSearchHit(
                    "标题".repeat(200), "https://example.test/" + index + "/" + "a".repeat(1500), "内容".repeat(2000), 0.9)).toList();
        };
        String output = new WebSearchTool(port).execute("{\"query\":\"java\",\"numResults\":100}", ToolContext.builder().userId(1L).build());
        var result = new ObjectMapper().readTree(output);
        assertEquals(5, limit.get());
        assertTrue(result.path("available").asBoolean());
        assertTrue(result.path("truncated").asBoolean());
        assertTrue(ContextWindow.estimateText(output) <= 12000);
        assertFalse(result.path("results").isEmpty());
        assertEquals("https://example.test/0/" + "a".repeat(1500), result.path("results").get(0).path("url").asText());
    }

    @Test void excessiveQueryIsRejectedBeforeCallingProviderAndFailuresDoNotEchoSecrets() {
        var calls = new AtomicInteger();
        var tool = new WebSearchTool((query, count) -> { calls.incrementAndGet(); throw new IllegalStateException("sk-secret private-query"); });
        String invalid = tool.execute("{\"query\":\"" + "x".repeat(513) + "\"}", ToolContext.builder().build());
        assertEquals(0, calls.get());
        assertTrue(invalid.contains("false"));
        String failed = tool.execute("{\"query\":\"java\"}", ToolContext.builder().build());
        assertFalse(failed.contains("sk-secret"));
        assertFalse(failed.contains("private-query"));
    }
}
