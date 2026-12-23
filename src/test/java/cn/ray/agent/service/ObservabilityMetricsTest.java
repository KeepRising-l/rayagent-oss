package cn.ray.agent.service;

import cn.ray.agent.common.StreamCancelToken;
import cn.ray.agent.entity.ChatMessageEntity;
import cn.ray.agent.entity.ChatSession;
import cn.ray.agent.model.RagChunk;
import cn.ray.agent.service.chat.ChatEventSink;
import cn.ray.agent.service.chat.ChatService;
import cn.ray.agent.service.chat.ReActAgentService;
import cn.ray.agent.service.kb.rag.HybridRetriever;
import cn.ray.agent.service.kb.rag.RagChatService;
import cn.ray.agent.service.session.SessionService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 可观测性指标单元测试：验证 Micrometer 埋点（召回耗时/降级计数、Token 累计、SSE 活跃连接数）准确无泄漏。
 */
class ObservabilityMetricsTest {

    @Test
    void hybridRetrieverRecordsDurationAndDegradationCounterWhenDenseFails() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        HybridRetriever retriever = new HybridRetriever(
                (q, k, min, u, scopes) -> {
                    throw new RuntimeException("模拟向量库超时");
                },
                (q, k, min, u, scopes) -> List.of(RagChunk.builder()
                        .chunkId(1L).documentId(10L).documentTitle("doc")
                        .content("BM25 兜底内容").keywordScore(0.9).build()),
                Runnable::run,
                registry
        );

        List<RagChunk> results = retriever.search(
                HybridRetriever.RetrievalRequest.forEvaluation("测试查询", 10, 5, false)).chunks();
        assertEquals(1, results.size());

        Counter denseDegraded = registry.find("rag.recall.degraded").tag("path", "dense").counter();
        assertNotNull(denseDegraded, "向量路降级计数器应存在");
        assertEquals(1.0, denseDegraded.count(), "向量路异常应记录 1 次降级");

        Counter bm25Degraded = registry.find("rag.recall.degraded").tag("path", "bm25").counter();
        assertTrue(bm25Degraded == null || bm25Degraded.count() == 0.0, "BM25 正常返回不应记录降级");

        Timer denseTimer = registry.find("rag.recall.duration").tag("path", "dense").timer();
        Timer bm25Timer = registry.find("rag.recall.duration").tag("path", "bm25").timer();
        assertNotNull(denseTimer);
        assertNotNull(bm25Timer);
        assertEquals(1L, denseTimer.count());
        assertEquals(1L, bm25Timer.count());
    }

    @Test
    void chatServiceTracksActiveSseGaugeAndRecordsTokenCounterWithoutLeak() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        SessionService sessionService = mock(SessionService.class);
        ReActAgentService reActAgentService = mock(ReActAgentService.class);
        RagChatService ragChatService = mock(RagChatService.class);

        ChatSession session = ChatSession.builder().id(101L).userId(1L).mode("agent").scopeTag("ALL").build();
        ChatMessageEntity userMsg = ChatMessageEntity.builder().id(201L).content("hi").build();
        ChatMessageEntity assistantMsg = ChatMessageEntity.builder().id(202L).content("hello").build();

        when(sessionService.getOrCreateSession(eq(1L), any(), eq("agent"))).thenReturn(session);
        when(sessionService.saveMessage(eq(101L), eq(1L), eq("USER"), anyString(), eq("DONE"), isNull()))
                .thenReturn(userMsg);
        when(sessionService.saveMessage(eq(101L), eq(1L), eq("ASSISTANT"), anyString(), anyString(), any()))
                .thenReturn(assistantMsg);

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(reActAgentService.chat(eq(101L), eq(201L), anyString(), any(), any(), any(), any()))
                .thenAnswer(inv -> {
                    entered.countDown();
                    assertTrue(release.await(10, TimeUnit.SECONDS));
                    return new ReActAgentService.AgentReply("hello", List.of(), 321);
                });

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            ChatService chatService = new ChatService(
                    sessionService, reActAgentService, ragChatService, pool, registry);
            Gauge activeGauge = registry.find("chat.sse.active").gauge();
            assertNotNull(activeGauge);
            assertEquals(0.0, activeGauge.value());

            StreamCancelToken token = new StreamCancelToken();
            ChatEventSink noopSink = new ChatEventSink() {
                @Override public StreamCancelToken cancelToken() { return token; }
                @Override public void send(Object payload) {}
                @Override public void complete() {}
            };
            chatService.streamChat(1L, null, "agent", "hi", noopSink);

            assertTrue(entered.await(5, TimeUnit.SECONDS), "异步对话任务应已开始执行");
            assertEquals(1.0, activeGauge.value(), "流式对话进行中 chat.sse.active 应为 1");

            release.countDown();
            pool.shutdown();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));

            assertEquals(0.0, activeGauge.value(), "流式对话结束后 chat.sse.active 必须归零");
            Counter tokenCounter = registry.find("llm.tokens").tag("mode", "agent").counter();
            assertNotNull(tokenCounter);
            assertEquals(321.0, tokenCounter.count(), "应准确累加本次对话消耗的 Token 数");
        } finally {
            pool.shutdownNow();
        }
    }
}
