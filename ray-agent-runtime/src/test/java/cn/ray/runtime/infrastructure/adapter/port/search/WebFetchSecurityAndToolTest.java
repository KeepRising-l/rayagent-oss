package cn.ray.runtime.infrastructure.adapter.port.search;

import cn.ray.application.admin.service.SystemConfigService;
import cn.ray.application.security.OutboundUrlPolicy;
import cn.ray.domain.agent.adapter.port.WebFetchPort;
import cn.ray.domain.agent.adapter.port.WebSearchPort;
import cn.ray.domain.agent.model.entity.ArmoryRequest;
import cn.ray.domain.agent.model.entity.PreparedAgent;
import cn.ray.domain.agent.model.enums.AgentExecutionType;
import cn.ray.domain.agent.model.valobj.ModelConfig;
import cn.ray.domain.agent.service.armory.AgentArmoryService;
import cn.ray.domain.agent.service.armory.factory.DefaultArmoryFactory;
import cn.ray.domain.agent.service.tool.RagSearchTool;
import cn.ray.domain.agent.service.tool.WebFetchTool;
import cn.ray.domain.agent.adapter.port.ModelPort;
import cn.ray.domain.knowledge.adapter.port.KnowledgeSearchPort;
import cn.ray.domain.knowledge.service.answer.KnowledgeAnswerService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class WebFetchSecurityAndToolTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void outboundPolicyBlocksPrivateTargetsAndAllowsPublicWebUrlsWithQuery() {
        assertThrows(IllegalArgumentException.class,
                () -> OutboundUrlPolicy.requireSafePublicWebUrl("http://127.0.0.1/admin", false));
        assertThrows(IllegalArgumentException.class,
                () -> OutboundUrlPolicy.requireSafePublicWebUrl("http://localhost:9090/actuator", false));
        assertThrows(IllegalArgumentException.class,
                () -> OutboundUrlPolicy.requireSafePublicWebUrl("https://10.0.0.5/secret", false));
        assertThrows(IllegalArgumentException.class,
                () -> OutboundUrlPolicy.requireSafePublicWebUrl("http://169.254.169.254/latest/meta-data", false));
        assertThrows(IllegalArgumentException.class,
                () -> OutboundUrlPolicy.requireSafePublicWebUrl("file:///etc/passwd", false));
        assertThrows(IllegalArgumentException.class,
                () -> OutboundUrlPolicy.requireSafePublicWebUrl("https://user:pass@1.1.1.1/docs", false));
        assertThrows(IllegalArgumentException.class,
                () -> OutboundUrlPolicy.requireSafePublicWebUrl("https://1.1.1.1:8443/docs", false));

        String ok = OutboundUrlPolicy.requireSafePublicWebUrl("https://1.1.1.1/docs/api?lang=zh#section1", false);
        assertEquals("https://1.1.1.1/docs/api?lang=zh#section1", ok);
    }

    @Test
    void adapterExtractsHtmlTextFollowsBoundedRedirectsLimitsBytesAndRejectsBinary() throws Exception {
        var redirectHops = new AtomicInteger(0);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/start", exchange -> {
            redirectHops.incrementAndGet();
            exchange.getResponseHeaders().set("Location", "/article");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/loop", exchange -> {
            exchange.getResponseHeaders().set("Location", "/loop");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/article", exchange -> {
            byte[] html = """
                    <!doctype html>
                    <html>
                      <head>
                        <title>Spring &amp; AI 文档</title>
                        <style>.hidden{display:none}</style>
                        <script>console.log('ignore me')</script>
                      </head>
                      <body>
                        <h1>核心参数说明</h1>
                        <p>第一段内容：支持超时与并发控制。</p>
                        <p>第二段内容：默认连接超时 5 秒。</p>
                      </body>
                    </html>
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
            exchange.sendResponseHeaders(200, html.length);
            exchange.getResponseBody().write(html);
            exchange.close();
        });
        server.createContext("/huge", exchange -> {
            byte[] big = ("A".repeat(8192)).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
            exchange.sendResponseHeaders(200, big.length);
            exchange.getResponseBody().write(big);
            exchange.close();
        });
        server.createContext("/pdf", exchange -> {
            byte[] bin = "%PDF-1.7".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/pdf");
            exchange.sendResponseHeaders(200, bin.length);
            exchange.getResponseBody().write(bin);
            exchange.close();
        });
        server.start();

        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        try {
            HttpWebFetchAdapter strictAdapter = new HttpWebFetchAdapter();
            IllegalArgumentException ssrfEx = assertThrows(IllegalArgumentException.class,
                    () -> strictAdapter.fetch(baseUrl + "/article"));
            assertTrue(ssrfEx.getMessage().contains("80 或 443") || ssrfEx.getMessage().contains("私网"));

            HttpWebFetchAdapter adapter = new HttpWebFetchAdapter();
            setField(adapter, "allowPrivateEndpoints", true);
            setField(adapter, "maxRedirects", 2);
            setField(adapter, "maxBytes", 2048);

            // 1. 302 跟随 + HTML 提取与脚本/样式剥离
            WebFetchPort.FetchedPage page = adapter.fetch(baseUrl + "/start");
            assertEquals(1, redirectHops.get());
            assertEquals(baseUrl + "/article", page.finalUrl());
            assertEquals("Spring & AI 文档", page.title());
            assertTrue(page.content().contains("核心参数说明"));
            assertTrue(page.content().contains("第一段内容：支持超时与并发控制。"));
            assertFalse(page.content().contains("ignore me"));
            assertFalse(page.content().contains("display:none"));
            assertFalse(page.truncatedByBytes());

            // 2. 重定向循环超限拒绝
            IllegalStateException loopEx = assertThrows(IllegalStateException.class,
                    () -> adapter.fetch(baseUrl + "/loop"));
            assertTrue(loopEx.getMessage().contains("重定向次数过多"));

            // 3. 流式字节封顶防 OOM
            WebFetchPort.FetchedPage huge = adapter.fetch(baseUrl + "/huge");
            assertTrue(huge.truncatedByBytes());
            assertEquals(2048, huge.content().length());

            // 4. 二进制 MIME 拒绝
            IllegalStateException binEx = assertThrows(IllegalStateException.class,
                    () -> adapter.fetch(baseUrl + "/pdf"));
            assertTrue(binEx.getMessage().contains("非文本网页类型"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void webFetchToolEnforcesTokenBudgetRespectsAdminDisableAndForbidsMixingWithRag() throws Exception {
        WebFetchPort longPort = url -> new WebFetchPort.FetchedPage(
                url, "长文章", "甲".repeat(1200), "text/plain", false);
        WebFetchTool tool = new WebFetchTool(longPort);

        String outJson = tool.execute("{\"url\":\"https://example.test/doc\",\"maxTokens\":300}", null);
        JsonNode node = JSON.readTree(outJson);
        assertTrue(node.path("available").asBoolean());
        assertTrue(node.path("truncated").asBoolean());
        assertTrue(node.path("content").asText().length() <= 300);

        SystemConfigService configService = mock(SystemConfigService.class);
        when(configService.isToolEnabled("web_search")).thenReturn(false);
        HttpWebFetchAdapter disabledAdapter = new HttpWebFetchAdapter();
        setField(disabledAdapter, "systemConfigService", configService);

        String disabledJson = new WebFetchTool(disabledAdapter).execute("{\"url\":\"https://example.test/doc\"}", null);
        JsonNode err = JSON.readTree(disabledJson);
        assertFalse(err.path("available").asBoolean());
        assertTrue(err.path("error").asText().contains("已被管理员停用"));

        // 校验 Armory 装配边界：searchEnabled + webFetchPort 正常双装；与 rag_search 混装必抛异常
        var armory = new AgentArmoryService(new DefaultArmoryFactory(mock(KnowledgeAnswerService.class), Map.of()));
        var okPrepared = (PreparedAgent.Chat) armory.assemble(ArmoryRequest.builder()
                .type(AgentExecutionType.REACT).userId(1L)
                .modelSettings(ModelConfig.builder().model("test").build())
                .modelPort(mock(ModelPort.class))
                .webSearchPort(mock(WebSearchPort.class))
                .webFetchPort(longPort)
                .searchEnabled(true)
                .build());
        assertNotNull(okPrepared.agent());

        assertThrows(IllegalArgumentException.class, () -> armory.assemble(ArmoryRequest.builder()
                .type(AgentExecutionType.REACT).userId(1L)
                .modelSettings(ModelConfig.builder().model("test").build())
                .modelPort(mock(ModelPort.class))
                .ragTool(new RagSearchTool(mock(KnowledgeSearchPort.class), 0.4))
                .webFetchPort(longPort)
                .build()));
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }
}
