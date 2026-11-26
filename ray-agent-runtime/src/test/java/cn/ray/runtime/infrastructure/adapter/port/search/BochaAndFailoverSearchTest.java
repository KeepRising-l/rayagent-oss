package cn.ray.runtime.infrastructure.adapter.port.search;

import cn.ray.application.admin.service.SystemConfigService;
import cn.ray.domain.agent.adapter.port.WebSearchPort;
import cn.ray.domain.agent.service.tool.WebSearchTool;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class BochaAndFailoverSearchTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void bochaAdapterParsesWebPagesSummarySnippetAndFiltersImages() throws Exception {
        var requestBody = new AtomicReference<String>();
        var authHeader = new AtomicReference<String>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/web-search", exchange -> {
            authHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] response = """
                    {
                      "code": 200,
                      "msg": null,
                      "data": {
                        "webPages": {
                          "value": [
                            {
                              "name": "主摘要结果",
                              "url": "https://example.test/p1",
                              "snippet": "较短片段1",
                              "summary": "完整的博查网页摘要1"
                            },
                            {
                              "name": "回退片段结果",
                              "url": "https://example.test/p2",
                              "snippet": "只有片段2",
                              "summary": "   "
                            }
                          ]
                        },
                        "images": {
                          "value": [
                            {"name": "配图A", "contentUrl": "https://example.test/a.png"},
                            {"name": "", "thumbnailUrl": "https://example.test/b.jpg"},
                            {"name": "非法协议", "contentUrl": "javascript:alert(1)"}
                          ]
                        }
                      }
                    }
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            BochaSearchAdapter adapter = new BochaSearchAdapter();
            setField(adapter, "apiUrl", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/web-search");
            setField(adapter, "apiKey", "test-bocha-key");
            setField(adapter, "freshness", "noLimit");

            WebSearchPort.SearchResult withImages = adapter.search("Spring AI 面试题", 3, true);
            assertEquals("Bearer test-bocha-key", authHeader.get());
            JsonNode req = JSON.readTree(requestBody.get());
            assertEquals("Spring AI 面试题", req.path("query").asText());
            assertTrue(req.path("summary").asBoolean());
            assertEquals(3, req.path("count").asInt());
            assertEquals("noLimit", req.path("freshness").asText());

            assertEquals(2, withImages.results().size());
            assertEquals("主摘要结果", withImages.results().get(0).title());
            assertEquals("完整的博查网页摘要1", withImages.results().get(0).content());
            assertEquals("只有片段2", withImages.results().get(1).content());

            assertEquals(2, withImages.images().size());
            assertEquals("https://example.test/a.png", withImages.images().get(0).url());
            assertEquals("配图A", withImages.images().get(0).description());
            assertEquals("https://example.test/b.jpg", withImages.images().get(1).url());
            assertEquals("搜索图片", withImages.images().get(1).description());

            WebSearchPort.SearchResult withoutImages = adapter.search("Spring AI 面试题", 3, false);
            assertEquals(2, withoutImages.results().size());
            assertTrue(withoutImages.images().isEmpty());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void bochaAdapterThrowsOnHttpErrorOrNon200BusinessCode() throws Exception {
        var statusToReturn = new AtomicInteger(429);
        var bodyToReturn = new AtomicReference<>("{\"message\":\"rate limited\"}");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/web-search", exchange -> {
            byte[] response = bodyToReturn.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(statusToReturn.get(), response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            BochaSearchAdapter adapter = new BochaSearchAdapter();
            setField(adapter, "apiUrl", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/web-search");
            setField(adapter, "apiKey", "test-bocha-key");

            IllegalStateException httpErr = assertThrows(IllegalStateException.class,
                    () -> adapter.search("test", 2));
            assertTrue(httpErr.getMessage().contains("429"));

            statusToReturn.set(200);
            bodyToReturn.set("{\"code\":403,\"msg\":\"insufficient balance\",\"data\":null}");
            IllegalStateException bizErr = assertThrows(IllegalStateException.class,
                    () -> adapter.search("test", 2));
            assertTrue(bizErr.getMessage().contains("403"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void failoverUsesPrimaryWhenHealthyAndDoesNotCallSecondary() {
        AtomicInteger primaryCalls = new AtomicInteger();
        AtomicInteger secondaryCalls = new AtomicInteger();
        WebSearchPort primary = (q, max) -> {
            primaryCalls.incrementAndGet();
            return List.of(new WebSearchPort.WebSearchHit("Tavily 结果", "https://tavily.test/1", "主源摘要", 0.9));
        };
        WebSearchPort secondary = (q, max) -> {
            secondaryCalls.incrementAndGet();
            return List.of(new WebSearchPort.WebSearchHit("Bocha 结果", "https://bocha.test/1", "备源摘要", 0.0));
        };

        var failover = new FailoverWebSearchAdapter(primary, secondary, () -> true, null, 3, 60_000L, System::currentTimeMillis);
        var hits = failover.search("Java 21", 5);

        assertEquals(1, hits.size());
        assertEquals("Tavily 结果", hits.get(0).title());
        assertEquals(1, primaryCalls.get());
        assertEquals(0, secondaryCalls.get());
        assertFalse(failover.isPrimaryCircuitOpen());
    }

    @Test
    void failoverSwitchesToSecondaryOnQuotaErrorAndEntersCooldown() {
        AtomicInteger primaryCalls = new AtomicInteger();
        AtomicInteger secondaryCalls = new AtomicInteger();
        AtomicLong clock = new AtomicLong(1_000_000L);

        WebSearchPort primary = (q, max) -> {
            primaryCalls.incrementAndGet();
            throw new IllegalStateException("Tavily 返回 429: quota exceeded");
        };
        WebSearchPort secondary = (q, max) -> {
            secondaryCalls.incrementAndGet();
            return List.of(new WebSearchPort.WebSearchHit("博查兜底", "https://bocha.test/fallback", "兜底摘要", 0.0));
        };

        var failover = new FailoverWebSearchAdapter(primary, secondary, () -> true, null, 3, 60_000L, clock::get);

        // 首次遇 429：切至备用源并立即进入熔断冷却
        List<WebSearchPort.WebSearchHit> first = failover.search("最新新闻", 5);
        assertEquals("博查兜底", first.get(0).title());
        assertEquals(1, primaryCalls.get());
        assertEquals(1, secondaryCalls.get());
        assertTrue(failover.isPrimaryCircuitOpen());

        // 冷却期内二次调用：跳过主源，直连备用源
        clock.addAndGet(30_000L);
        List<WebSearchPort.WebSearchHit> second = failover.search("继续查", 5);
        assertEquals("博查兜底", second.get(0).title());
        assertEquals(1, primaryCalls.get());
        assertEquals(2, secondaryCalls.get());
    }

    @Test
    void failoverOpensCircuitAfterThresholdAndRecoversAfterCooldown() {
        AtomicInteger primaryCalls = new AtomicInteger();
        AtomicInteger secondaryCalls = new AtomicInteger();
        AtomicLong clock = new AtomicLong(10_000L);
        var primaryHealthy = new AtomicReference<>(false);

        WebSearchPort primary = (q, max) -> {
            primaryCalls.incrementAndGet();
            if (!primaryHealthy.get()) {
                throw new RuntimeException("联网搜索失败: connection reset");
            }
            return List.of(new WebSearchPort.WebSearchHit("Tavily 恢复", "https://tavily.test/recovered", "恢复摘要", 1.0));
        };
        WebSearchPort secondary = (q, max) -> {
            secondaryCalls.incrementAndGet();
            return List.of(new WebSearchPort.WebSearchHit("Bocha 兜底", "https://bocha.test/1", "兜底摘要", 0.0));
        };

        var failover = new FailoverWebSearchAdapter(primary, secondary, () -> true, null, 2, 30_000L, clock::get);

        // 第 1 次普通异常：切备用，未达到阈值 2，不打开熔断
        failover.search("q1", 3);
        assertEquals(1, failover.consecutivePrimaryFailures());
        assertFalse(failover.isPrimaryCircuitOpen());

        // 第 2 次普通异常：达到阈值 2，打开熔断
        failover.search("q2", 3);
        assertEquals(2, primaryCalls.get());
        assertEquals(2, secondaryCalls.get());
        assertTrue(failover.isPrimaryCircuitOpen());

        // 冷却期内直连备用
        clock.addAndGet(10_000L);
        failover.search("q3", 3);
        assertEquals(2, primaryCalls.get());
        assertEquals(3, secondaryCalls.get());

        // 冷却期满，主源恢复：半开探测成功并切回主源
        primaryHealthy.set(true);
        clock.addAndGet(25_000L);
        List<WebSearchPort.WebSearchHit> recovered = failover.search("q4", 3);
        assertEquals("Tavily 恢复", recovered.get(0).title());
        assertEquals(3, primaryCalls.get());
        assertEquals(3, secondaryCalls.get());
        assertFalse(failover.isPrimaryCircuitOpen());
        assertEquals(0, failover.consecutivePrimaryFailures());
    }

    @Test
    void failoverDoesNotBypassAdminToolDisableSwitch() {
        AtomicInteger secondaryCalls = new AtomicInteger();
        SystemConfigService configService = mock(SystemConfigService.class);
        when(configService.isToolEnabled("web_search")).thenReturn(false);

        WebSearchPort primary = (q, max) -> {
            throw new IllegalStateException("联网搜索工具已被管理员停用");
        };
        WebSearchPort secondary = (q, max) -> {
            secondaryCalls.incrementAndGet();
            return List.of(new WebSearchPort.WebSearchHit("不应返回", "https://bocha.test/nope", "", 0.0));
        };

        var failover = new FailoverWebSearchAdapter(primary, secondary, () -> true, configService, 3, 60_000L, System::currentTimeMillis);
        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> failover.search("test", 3));
        assertTrue(ex.getMessage().contains("已被管理员停用"));
        assertEquals(0, secondaryCalls.get());
    }

    @Test
    void failoverRethrowsPrimaryWhenSecondaryUnconfiguredAndReportsBothWhenBothFail() throws Exception {
        WebSearchPort failingPrimary = (q, max) -> {
            throw new IllegalStateException("Tavily API key 未配置（search.tavily.key）");
        };
        AtomicInteger secondaryCalls = new AtomicInteger();
        WebSearchPort failingSecondary = (q, max) -> {
            secondaryCalls.incrementAndGet();
            throw new IllegalStateException("Bocha 返回 500: internal error");
        };

        // 备用源未配置时直接透传主源异常，不触发备用源调用
        var noBackup = new FailoverWebSearchAdapter(failingPrimary, failingSecondary, () -> false, null, 3, 60_000L, System::currentTimeMillis);
        IllegalStateException noBackupEx = assertThrows(IllegalStateException.class, () -> noBackup.search("test", 3));
        assertTrue(noBackupEx.getMessage().contains("Tavily API key 未配置"));
        assertEquals(0, secondaryCalls.get());

        // 备用源已配置但主备均失败时，抛脱敏汇总异常且 WebSearchTool 转为标准不可用 JSON
        var bothFail = new FailoverWebSearchAdapter(failingPrimary, failingSecondary, () -> true, null, 3, 60_000L, System::currentTimeMillis);
        IllegalStateException bothEx = assertThrows(IllegalStateException.class, () -> bothFail.search("test", 3));
        assertTrue(bothEx.getMessage().contains("主备联网搜索均不可用"));
        assertEquals(1, secondaryCalls.get());

        String toolJson = new WebSearchTool(bothFail).execute("{\"query\":\"test\"}", null);
        JsonNode parsed = JSON.readTree(toolJson);
        assertFalse(parsed.path("available").asBoolean());
        assertEquals("联网搜索暂不可用，请稍后重试", parsed.path("error").asText());
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }
}
