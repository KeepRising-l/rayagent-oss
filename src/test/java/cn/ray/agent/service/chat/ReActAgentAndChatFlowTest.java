package cn.ray.agent.service.chat;

import cn.ray.agent.client.LlmClient;
import cn.ray.agent.client.TavilyClient;
import cn.ray.agent.common.StreamCancelToken;
import cn.ray.agent.config.ThreadPoolConfig;
import cn.ray.agent.entity.ChatMessageEntity;
import cn.ray.agent.entity.IngestionTaskEntity;
import cn.ray.agent.model.LlmMessage;
import cn.ray.agent.service.chat.tool.AgentToolContext;
import cn.ray.agent.service.chat.tool.KbSearchTool;
import cn.ray.agent.service.kb.ingestion.IngestionService;
import cn.ray.agent.service.kb.rag.RagChatService;
import cn.ray.agent.service.session.SessionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ReActAgentAndChatFlowTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ReActAgentService reActAgentService;

    @Autowired
    private SessionService sessionService;

    @Autowired
    private RagChatService ragChatService;

    @Autowired
    private RateLimitService rateLimitService;

    @Autowired
    private IngestionService ingestionService;

    @Autowired
    private KbSearchTool kbSearchTool;

    @MockBean
    private LlmClient llmClient;

    @BeforeEach
    void resetRateLimitState() {
        rateLimitService.resetLocalState();
    }

    @MockBean
    private TavilyClient tavilyClient;

    @Test
    void multiStepReActToolCallPersistsAnswerAndCitationsOverHttpSse() throws Exception {
        when(tavilyClient.search(eq("Java 21 虚拟线程"), anyInt())).thenReturn(List.of(
                new TavilyClient.SearchHit("JEP 444 官方文档", "https://openjdk.org/jeps/444", "虚拟线程在 JDK 21 正式转正。", 0.95)
        ));

        AtomicInteger stepCounter = new AtomicInteger(0);
        when(llmClient.streamChat(anyString(), anyList(), anyList(), any(), any(StreamCancelToken.class))).thenAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            List<LlmMessage> msgs = invocation.getArgument(1);
            @SuppressWarnings("unchecked")
            Consumer<String> onDelta = invocation.getArgument(3);

            int callNo = stepCounter.incrementAndGet();
            if (callNo == 1) {
                return new LlmClient.StreamResult("", List.of(
                        new LlmMessage.ToolCall("call_1", "web_search", "{\"query\":\"Java 21 虚拟线程\"}")
                ), "tool_calls");
            }
            // 验证第 2 步传入大模型的消息严格包含 assistant(tool_calls) + tool(tool_call_id="call_1")
            LlmMessage toolMsg = msgs.get(msgs.size() - 1);
            assertEquals("tool", toolMsg.getRole());
            assertEquals("call_1", toolMsg.getToolCallId());
            assertTrue(toolMsg.getContent().contains("JEP 444"));

            String finalAnswer = "JDK 21 中虚拟线程（JEP 444）已正式发布。";
            if (onDelta != null) {
                onDelta.accept(finalAnswer);
            }
            return new LlmClient.StreamResult(finalAnswer, List.of(), "stop");
        });

        MvcResult started = mockMvc.perform(post("/api/chat/stream")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"Java 21 虚拟线程发布了吗？\",\"mode\":\"agent\"}"))
                .andExpect(request().asyncStarted())
                .andReturn();

        MvcResult completed = mockMvc.perform(asyncDispatch(started))
                .andExpect(status().isOk())
                .andReturn();

        String sseBody = completed.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(sseBody.contains("\"tool_call\":\"web_search\""));
        assertTrue(sseBody.contains("JDK 21 中虚拟线程（JEP 444）已正式发布。"));
        assertTrue(sseBody.contains("\"done\":true"));

        var sessions = sessionService.listSessions(1L, "agent");
        assertFalse(sessions.isEmpty());
        List<ChatMessageEntity> savedMessages = sessionService.listMessages(sessions.get(0).getId());
        assertEquals(2, savedMessages.size());
        assertEquals("USER", savedMessages.get(0).getRole());
        assertEquals("ASSISTANT", savedMessages.get(1).getRole());
        assertEquals("JDK 21 中虚拟线程（JEP 444）已正式发布。", savedMessages.get(1).getContent());
        assertNotNull(savedMessages.get(1).getCitations());
        assertTrue(savedMessages.get(1).getCitations().contains("https://openjdk.org/jeps/444"));
    }

    @Test
    void forcesToolFreeSummaryWhenReActHitsMaxSteps() {
        when(tavilyClient.search(anyString(), anyInt())).thenReturn(List.of(
                new TavilyClient.SearchHit("资料", "https://example.com/a", "摘要内容", 0.8)
        ));

        AtomicInteger distinctStep = new AtomicInteger(0);
        when(llmClient.streamChat(anyString(), anyList(), anyList(), any(), any(StreamCancelToken.class))).thenAnswer(invocation -> {
            List<?> toolsArg = invocation.getArgument(2);
            @SuppressWarnings("unchecked")
            Consumer<String> onDelta = invocation.getArgument(3);
            if (toolsArg != null && !toolsArg.isEmpty()) {
                int n = distinctStep.incrementAndGet();
                // 每次换不同参数测试真正跑满 maxSteps=6 上限（不被 LoopGuard 同参提前拦截）
                return new LlmClient.StreamResult("", List.of(
                        new LlmMessage.ToolCall("call_loop_" + n, "web_search", "{\"query\":\"loop-" + n + "\"}")
                ), "tool_calls");
            }
            // 当 ReAct 达到 maxSteps 传空工具列表时，模型只能输出总结正文
            if (onDelta != null) {
                onDelta.accept("已达到步数上限，基于已有资料总结如下。");
            }
            return new LlmClient.StreamResult("已达到步数上限，基于已有资料总结如下。", List.of(), "stop");
        });

        var session = sessionService.createSession(2L, "agent", "ALL", "测试上限");
        var userMsg = sessionService.saveMessage(session.getId(), 2L, "USER", "测试死循环防护", "DONE", null);
        List<String> toolEvents = new ArrayList<>();

        ReActAgentService.AgentReply reply = reActAgentService.chat(
                session.getId(), userMsg.getId(), "测试死循环防护",
                delta -> {}, toolEvents::add, new AtomicBoolean(false));

        assertEquals(6, toolEvents.size(), "最多只允许执行 6 轮工具调用");
        assertEquals("已达到步数上限，基于已有资料总结如下。", reply.content());
    }

    @Test
    void heartbeatDetectsDeadSseClientAndImmediatelyCancelsUpstreamToken() throws Exception {
        CountDownLatch llmStarted = new CountDownLatch(1);
        CountDownLatch cancelObservedByLlm = new CountDownLatch(1);

        when(llmClient.streamChat(anyString(), anyList(), anyList(), any(), any(StreamCancelToken.class)))
                .thenAnswer(invocation -> {
                    StreamCancelToken token = invocation.getArgument(4);
                    llmStarted.countDown();
                    long deadline = System.currentTimeMillis() + 3000;
                    while (System.currentTimeMillis() < deadline && !token.isCancelled()) {
                        Thread.sleep(20);
                    }
                    if (token.isCancelled()) {
                        cancelObservedByLlm.countDown();
                    }
                    return new LlmClient.StreamResult("", List.of(), token.isCancelled() ? "cancelled" : "stop");
                });

        var workerPool = Executors.newSingleThreadExecutor();
        try (var heartbeatExecutor = new ThreadPoolConfig.SseHeartbeatExecutor()) {
            ChatService isolatedChatService = new ChatService(
                    sessionService, reActAgentService, ragChatService, workerPool, heartbeatExecutor);
            ReflectionTestUtils.setField(isolatedChatService, "sseHeartbeatMs", 50L);

            AtomicInteger heartbeatAttempts = new AtomicInteger(0);
            SseEmitter fakeDisconnectedEmitter = new SseEmitter(10_000L) {
                @Override
                public synchronized void send(SseEventBuilder builder) throws IOException {
                    for (var part : builder.build()) {
                        if (String.valueOf(part.getData()).contains("ping") && heartbeatAttempts.incrementAndGet() >= 2) {
                            throw new IOException("模拟浏览器关闭导致的 Broken pipe");
                        }
                    }
                }
            };

            StreamCancelToken cancelToken = new StreamCancelToken();
            isolatedChatService.streamChat(3L, null, "agent", "测试心跳感知断连", fakeDisconnectedEmitter, cancelToken);

            assertTrue(llmStarted.await(2, TimeUnit.SECONDS));
            assertTrue(cancelObservedByLlm.await(2, TimeUnit.SECONDS), "心跳写失败后必须立即把 StreamCancelToken 置为已取消并传给上游流");
            assertTrue(cancelToken.isCancelled());
            assertTrue(heartbeatAttempts.get() >= 2);
        } finally {
            workerPool.shutdownNow();
        }
    }

    @Test
    void loopGuardBreaksRepeatedToolCallsEarlyWithoutBurningTavilyQuota() {
        when(tavilyClient.search(eq("Redis热点key"), anyInt())).thenReturn(List.of(
                new TavilyClient.SearchHit("Redis 热点优化", "https://redis.io/hotkey", "本地缓存加随机后缀分片", 0.9)
        ));

        AtomicInteger llmRounds = new AtomicInteger(0);
        when(llmClient.streamChat(anyString(), anyList(), anyList(), any(), any(StreamCancelToken.class))).thenAnswer(invocation -> {
            List<?> toolsArg = invocation.getArgument(2);
            @SuppressWarnings("unchecked")
            Consumer<String> onDelta = invocation.getArgument(3);
            if (toolsArg == null || toolsArg.isEmpty()) {
                String finalAns = "已及时熔断重复调用，建议使用本地缓存与分片策略。";
                if (onDelta != null) {
                    onDelta.accept(finalAns);
                }
                return new LlmClient.StreamResult(finalAns, List.of(), "stop",
                        new LlmClient.TokenUsage(50, 20, 70));
            }
            int round = llmRounds.incrementAndGet();
            if (round == 1) {
                return new LlmClient.StreamResult("", List.of(
                        new LlmMessage.ToolCall("c1", "web_search", "{\"query\":\"Redis热点key\",\"numResults\":5}")
                ), "tool_calls", new LlmClient.TokenUsage(20, 10, 30));
            }
            // 第 2、3 轮换了 JSON 键顺序重复同样参数，触发 LoopGuard 拦截并达阈值 2 后直接熔断
            return new LlmClient.StreamResult("", List.of(
                    new LlmMessage.ToolCall("c" + round, "web_search", "{\"numResults\":5,\"query\":\"Redis热点key\"}")
            ), "tool_calls", new LlmClient.TokenUsage(20, 10, 30));
        });

        var session = sessionService.createSession(4L, "agent", "ALL", "LoopGuard测试");
        var userMsg = sessionService.saveMessage(session.getId(), 4L, "USER", "查热点key", "DONE", null);
        List<String> executedTools = new ArrayList<>();

        ReActAgentService.AgentReply reply = reActAgentService.chat(
                session.getId(), userMsg.getId(), "查热点key",
                delta -> {}, executedTools::add, new StreamCancelToken(),
                new AgentToolContext(4L, session.getId(), "ALL"));

        verify(tavilyClient, times(1)).search(eq("Redis热点key"), anyInt());
        assertEquals(1, executedTools.size(), "第 2、3 轮重复调用已被拦截且未再执行 Tavily");
        assertEquals(160, reply.totalTokens());
        assertTrue(reply.content().contains("及时熔断"));
    }

    @Test
    void kbSearchToolEnforcesTenantIsolationAndReturnsChunkCitationsInAgentMode() {
        var u1 = ingestionService.submitUpload("gray-release.md", "灰度发布规范",
                new ByteArrayInputStream("# 灰度发布\n采用网关权重切分与染色 Header 控制灰度发布流量。".getBytes(StandardCharsets.UTF_8)),
                2001L, "运维", null);
        ingestionService.processTask(new IngestionTaskEntity.TaskMessage(u1.taskId(), u1.documentVersion()));

        var u2 = ingestionService.submitUpload("finance-secret.md", "机密财务数据",
                new ByteArrayInputStream("# 财务机密\nQ4机密财务利润与薪资预算清单。".getBytes(StandardCharsets.UTF_8)),
                2002L, "财务", null);
        ingestionService.processTask(new IngestionTaskEntity.TaskMessage(u2.taskId(), u2.documentVersion()));

        // 1. 无鉴权上下文时直接拒绝检索
        assertTrue(kbSearchTool.execute("{\"query\":\"灰度发布\"}").contentForModel().contains("\"available\":false"));

        // 2. 用户 2001 搜索用户 2002 的机密词必须 0 命中，彻底隔离租户数据
        var crossTenantRes = kbSearchTool.execute(
                "{\"query\":\"机密财务利润\"}", new AgentToolContext(2001L, 10L, "ALL"));
        assertTrue(crossTenantRes.contentForModel().contains("\"hits\":0"));
        assertTrue(crossTenantRes.citations().isEmpty());

        // 3. 在 Agent ReAct 流程中触发 kb_search，验证 chunkId 引用保留且带入最终 AgentReply
        AtomicInteger step = new AtomicInteger(0);
        when(llmClient.streamChat(anyString(), anyList(), anyList(), any(), any(StreamCancelToken.class))).thenAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            List<LlmMessage> msgs = invocation.getArgument(1);
            @SuppressWarnings("unchecked")
            Consumer<String> onDelta = invocation.getArgument(3);
            if (step.incrementAndGet() == 1) {
                return new LlmClient.StreamResult("", List.of(
                        new LlmMessage.ToolCall("kb_1", "kb_search", "{\"query\":\"灰度发布流量染色\"}")
                ), "tool_calls", new LlmClient.TokenUsage(30, 10, 40));
            }
            String toolObs = msgs.get(msgs.size() - 1).getContent();
            assertTrue(toolObs.contains("网关权重切分"), "Agent 必须拿到个人知识库分块原文");
            String ans = "根据您的个人笔记，灰度发布采用网关权重切分与染色 Header。";
            if (onDelta != null) {
                onDelta.accept(ans);
            }
            return new LlmClient.StreamResult(ans, List.of(), "stop", new LlmClient.TokenUsage(50, 20, 70));
        });

        var session = sessionService.createSession(2001L, "agent", "ALL", "Agent查知识库");
        var userMsg = sessionService.saveMessage(session.getId(), 2001L, "USER", "我笔记里灰度发布怎么做的？", "DONE", null);

        ReActAgentService.AgentReply reply = reActAgentService.chat(
                session.getId(), userMsg.getId(), "我笔记里灰度发布怎么做的？",
                delta -> {}, tool -> {}, new StreamCancelToken(),
                new AgentToolContext(2001L, session.getId(), "ALL"));

        assertEquals(1, reply.citations().size(), "即使知识库引用 url 为空，chunkId 引用也必须保留");
        assertEquals("灰度发布规范", reply.citations().get(0).getTitle());
        assertNotNull(reply.citations().get(0).getChunkId());
        assertEquals(110, reply.totalTokens());
    }

    @Test
    void rateLimiterBlocksOverQuotaRequestOverHttpSseBeforePersistingUserMessage() throws Exception {
        rateLimitService.recordTokenUsage(1L, 300_000);
        int beforeSessions = sessionService.listSessions(1L, "agent").size();

        MvcResult result = mockMvc.perform(post("/api/chat/stream")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"额度耗尽后尝试提问\",\"mode\":\"agent\"}"))
                .andExpect(status().isOk())
                .andReturn();

        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(body.contains("Token 额度已用完"));
        assertEquals(beforeSessions, sessionService.listSessions(1L, "agent").size(),
                "被限流拒绝的请求不得污染数据库新建空会话");
    }
}
