package cn.ray.agent.service.chat;

import cn.ray.agent.client.EmbeddingClient;
import cn.ray.agent.common.BizException;
import cn.ray.agent.service.chat.tool.AgentTool;
import cn.ray.agent.service.chat.tool.SsrfGuard;
import cn.ray.agent.service.chat.tool.WebFetchTool;
import cn.ray.agent.service.kb.rag.QueryEmbeddingCache;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.test.util.ReflectionTestUtils;

import javax.net.ssl.SSLSession;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class Batch3GuardAndRedisTest {

    @Test
    @SuppressWarnings("unchecked")
    void queryEmbeddingCacheNormalizesKeyHitsRedisAndFallsBackOnRedisError() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);

        QueryEmbeddingCache cache = new QueryEmbeddingCache(redis);
        EmbeddingClient client = new EmbeddingClient(cache);
        ReflectionTestUtils.setField(client, "model", "BAAI/bge-m3");
        ReflectionTestUtils.setField(client, "localFallback", true);

        Map<String, String> store = new java.util.HashMap<>();
        when(valueOps.get(anyString())).thenAnswer(inv -> store.get(inv.<String>getArgument(0)));
        doAnswer(inv -> {
            store.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(valueOps).set(anyString(), anyString(), any(Duration.class));

        float[] firstVec = client.embed("  Spring   Boot  限流  ");
        float[] cachedVec = client.embed("spring boot 限流");

        assertArrayEquals(firstVec, cachedVec, 1e-7f, "归一化后同义空格/大小写提问应命中同一 Redis 缓存并无损还原向量");
        verify(valueOps, times(1)).set(anyString(), anyString(), any(Duration.class));
        assertTrue(store.keySet().iterator().next().startsWith("rayagent:emb:v1:BAAI/bge-m3:"));

        // Redis 异常时必须无缝穿透降级，绝不中断检索
        when(valueOps.get(anyString())).thenThrow(new RuntimeException("Redis 连接超时"));
        float[] fallbackVec = client.embed("Redis 故障降级查询");
        assertNotNull(fallbackVec);
        assertEquals(EmbeddingClient.DEFAULT_DIM, fallbackVec.length);
    }

    @Test
    @SuppressWarnings("unchecked")
    void rateLimitServiceEnforcesRedisLuaCodesAndLocalSlidingAndDailyTokenQuotas() {
        // 1. 验证 Redis Lua 模式严格传出 Cluster 同槽 HashTag Key 与判定 -1 / -2 拦截码
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        RateLimitService redisLimiter = new RateLimitService(redis);
        when(redis.execute(eq(RateLimitService.ACQUIRE_LUA_SCRIPT), anyList(), any(), any(), any(), any(), any()))
                .thenReturn(1L)
                .thenReturn(-1L)
                .thenReturn(-2L);

        assertDoesNotThrow(() -> redisLimiter.checkAndAcquire(101L));

        BizException qpmEx = assertThrows(BizException.class, () -> redisLimiter.checkAndAcquire(101L));
        assertEquals(429, qpmEx.getCode());
        assertTrue(qpmEx.getMessage().contains("分钟级滑动限流"));

        BizException quotaEx = assertThrows(BizException.class, () -> redisLimiter.checkAndAcquire(101L));
        assertEquals(429, quotaEx.getCode());
        assertTrue(quotaEx.getMessage().contains("Token 额度已用完"));

        verify(redis, times(3)).execute(
                any(RedisScript.class),
                argThat((List<String> keys) -> keys.size() == 2
                        && keys.get(0).contains("{101}") && keys.get(1).contains("{101}")),
                any(), any(), any(), any(), any());

        // 2. 验证无 Redis 内存兜底模式的滑动窗口（2 次/60s）与日额度（100 Token）
        RateLimitService localLimiter = new RateLimitService((StringRedisTemplate) null);
        ReflectionTestUtils.setField(localLimiter, "qpmLimit", 5);
        ReflectionTestUtils.setField(localLimiter, "dailyTokenQuota", 100L);

        localLimiter.checkAndAcquire(202L);
        localLimiter.recordTokenUsage(202L, 100);
        assertEquals(100L, localLimiter.getUsedDailyTokens(202L));
        BizException localQuotaEx = assertThrows(BizException.class, () -> localLimiter.checkAndAcquire(202L));
        assertTrue(localQuotaEx.getMessage().contains("Token 额度"));

        ReflectionTestUtils.setField(localLimiter, "qpmLimit", 2);
        ReflectionTestUtils.setField(localLimiter, "dailyTokenQuota", 10000L);
        localLimiter.checkAndAcquire(303L);
        localLimiter.checkAndAcquire(303L);
        BizException localQpmEx = assertThrows(BizException.class, () -> localLimiter.checkAndAcquire(303L));
        assertTrue(localQpmEx.getMessage().contains("滑动限流"));
    }

    @Test
    void loopGuardDetectsCanonicalDuplicateAndPingPongOscillation() {
        // 1. 严格同参连调拦截 + 熔断阈值验证
        LoopGuard strictGuard = new LoopGuard(2, 2);
        LoopGuard.Tracker strictTracker = strictGuard.newTracker();
        assertTrue(strictTracker.evaluate("web_search", "{\"a\":1,\"b\":2}").allowed());
        LoopGuard.CheckOutcome second = strictTracker.evaluate("web_search", "{\"b\": 2, \"a\": 1}");
        assertFalse(second.allowed());
        assertFalse(second.circuitBreak(), "第 1 次拦截暂不直接熔断，先给模型换参纠偏机会");
        LoopGuard.CheckOutcome third = strictTracker.evaluate("web_search", "{\"a\":1,\"b\":2}");
        assertFalse(third.allowed());
        assertTrue(third.circuitBreak(), "累计达到熔断阈值 2 后应立即跳出工具循环收尾");

        // 2. 在允许单次重试（maxSameCall=3）的配置下独立验证 A -> B -> A -> B 震荡检测
        LoopGuard oscGuard = new LoopGuard(3, 1);
        LoopGuard.Tracker oscTracker = oscGuard.newTracker();
        assertTrue(oscTracker.evaluate("web_fetch", "{\"url\":\"https://a.com\"}").allowed());
        assertTrue(oscTracker.evaluate("web_fetch", "{\"url\":\"https://b.com\"}").allowed());
        assertTrue(oscTracker.evaluate("web_fetch", "{\"url\":\"https://a.com\"}").allowed());
        LoopGuard.CheckOutcome osc = oscTracker.evaluate("web_fetch", "{\"url\":\"https://b.com\"}");
        assertFalse(osc.allowed());
        assertTrue(osc.reason().contains("震荡"));
        assertTrue(osc.circuitBreak());
    }

    @Test
    @SuppressWarnings("unchecked")
    void ssrfGuardAndWebFetchToolBlockPrivateMetadataRedirectsAndExtractSafeHtml() throws Exception {
        // 1. 直接验证恶意地址/协议/内网 IP/CGNAT/IPv6 ULA 拦截
        SsrfGuard realGuard = new SsrfGuard();
        for (String badUrl : List.of(
                "file:///etc/passwd",
                "http://admin:secret@example.com/path",
                "http://localhost:9090/api/chat",
                "http://127.0.0.1:8080/actuator",
                "http://169.254.169.254/latest/meta-data/",
                "http://10.0.0.1/internal",
                "http://172.16.10.2/redis",
                "http://192.168.1.1/",
                "http://100.64.0.1/cgnat",
                "http://[::1]/",
                "http://[fc00::1]/private"
        )) {
            assertThrows(IllegalArgumentException.class, () -> realGuard.validateUrl(badUrl),
                    "必须拦截危险 URL: " + badUrl);
        }

        // 2. DNS 劫持返回内网 IP 拦截
        SsrfGuard dnsHijackedGuard = new SsrfGuard(host -> new InetAddress[]{InetAddress.getByName("169.254.169.254")});
        assertThrows(IllegalArgumentException.class, () -> dnsHijackedGuard.validateUrl("https://evil.public-look.example/"));

        // 3. 验证 302 跳转内网攻击被 WebFetchTool 在发出第 2 次 HTTP 请求前直接拦截
        SsrfGuard publicOnlyGuard = new SsrfGuard(host -> {
            if ("docs.public.example".equals(host)) {
                return new InetAddress[]{InetAddress.getByName("93.184.216.34")};
            }
            return InetAddress.getAllByName(host);
        });
        HttpClient mockClient = mock(HttpClient.class);
        HttpResponse<InputStream> redirectResp = mockHttpResponse(302, Map.of("Location", List.of("http://169.254.169.254/latest/meta-data")), "");
        when(mockClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(redirectResp);

        WebFetchTool fetchTool = new WebFetchTool(publicOnlyGuard, mockClient);
        AgentTool.ToolResult redirectResult = fetchTool.execute("{\"url\":\"https://docs.public.example/guide\"}");
        assertTrue(redirectResult.contentForModel().contains("\"available\":false"));
        assertTrue(redirectResult.contentForModel().contains("SSRF"));
        verify(mockClient, times(1)).send(any(), any());

        // 4. 验证安全网页抓取清理 <script>/<style> 标签并返回引用卡片
        AtomicInteger calls = new AtomicInteger(0);
        HttpClient safeClient = mock(HttpClient.class);
        when(safeClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenAnswer(inv -> {
            calls.incrementAndGet();
            return mockHttpResponse(200,
                    Map.of("Content-Type", List.of("text/html; charset=utf-8")),
                    "<html><head><title>Spring 文档</title><script>alert(1)</script></head><body><h1>事务管理</h1><p>声明式事务基于 AOP 实现。</p></body></html>");
        });
        WebFetchTool safeFetchTool = new WebFetchTool(publicOnlyGuard, safeClient);
        AgentTool.ToolResult okResult = safeFetchTool.execute("{\"url\":\"https://docs.public.example/tx\"}");
        assertEquals(1, calls.get());
        assertTrue(okResult.contentForModel().contains("\"available\":true"));
        assertTrue(okResult.contentForModel().contains("声明式事务基于 AOP 实现"));
        assertFalse(okResult.contentForModel().contains("alert(1)"));
        assertEquals(1, okResult.citations().size());
        assertEquals("Spring 文档", okResult.citations().get(0).getTitle());
    }

    private static HttpResponse<InputStream> mockHttpResponse(int status, Map<String, List<String>> headers, String body) {
        return new HttpResponse<>() {
            @Override public int statusCode() { return status; }
            @Override public HttpRequest request() { return null; }
            @Override public Optional<HttpResponse<InputStream>> previousResponse() { return Optional.empty(); }
            @Override public HttpHeaders headers() { return HttpHeaders.of(headers, (k, v) -> true); }
            @Override public InputStream body() { return new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)); }
            @Override public Optional<SSLSession> sslSession() { return Optional.empty(); }
            @Override public URI uri() { return URI.create("https://docs.public.example"); }
            @Override public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
        };
    }
}
