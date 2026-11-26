package cn.ray.application.kb.service.answer;

import cn.ray.application.agent.model.LlmOverride;

import cn.ray.application.content.MessageContent;
import cn.ray.application.usage.model.UsageRecordEntity;
import cn.ray.application.usage.port.UsageRepository;
import cn.ray.application.usage.service.UsageCollector;
import cn.ray.domain.agent.adapter.port.ModelPort;
import cn.ray.domain.agent.service.armory.AgentArmoryService;
import cn.ray.domain.agent.service.armory.factory.DefaultArmoryFactory;
import cn.ray.domain.agent.model.message.ModelChunk;
import cn.ray.domain.agent.model.message.ModelMessage;
import cn.ray.domain.agent.model.valobj.ModelConfig;
import cn.ray.domain.knowledge.model.valobj.KnowledgeChunk;
import cn.ray.domain.knowledge.service.answer.KnowledgeAnswerService;
import cn.ray.domain.knowledge.service.rag.CitationAssembler;
import cn.ray.domain.knowledge.service.rag.HybridRetriever;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class KbChatServiceBoundaryTest {
    @Test
    void alreadyCancelledRequestDoesNotRetrieveGenerateOrEmitCompletion() {
        HybridRetriever retriever = mock(HybridRetriever.class);
        ModelPort model = mock(ModelPort.class);
        UsageRepository repository = mock(UsageRepository.class);
        KbChatService.Cancellation cancellation = new KbChatService.Cancellation();
        cancellation.cancel();
        Recording output = new Recording();

        service(retriever, model, repository).answer("问题", 7L, 9L, null, List.of(), null, cancellation, output);

        verifyNoInteractions(retriever, model, repository);
        assertTrue(output.text.isEmpty());
        assertTrue(output.errors.isEmpty());
        assertEquals(0, output.completions.get());
    }

    @Test
    void documentCallsKeepByokContentProtocolAndUsageOwnershipPerRequest() throws Exception {
        HybridRetriever retriever = mock(HybridRetriever.class);
        ModelPort model = mock(ModelPort.class);
        List<ModelConfig> configs = new CopyOnWriteArrayList<>();
        when(model.stream(any(), anyList())).thenAnswer(invocation -> {
            configs.add(invocation.getArgument(0));
            return completedAnswer("信息不足，请补充你的项目职责。");
        });
        UsageRepository repository = mock(UsageRepository.class);
        KbChatService app = service(retriever, model, repository);
        Recording first = new Recording();
        Recording second = new Recording();
        List<ModelMessage> history = List.of(ModelMessage.builder().role("assistant").content("项目是什么").build());

        app.answerWithSystemPrompt("我的职责", 7L, 9L, "面试全文", "INTERVIEW", history,
                new LlmOverride("https://custom.invalid/v1", "test-key", "custom-model"),
                new KbChatService.Cancellation(), first);
        first.await();
        app.answerWithSystemPrompt("继续精读", 8L, 10L, "精读全文", "KB", List.of(), null,
                new KbChatService.Cancellation(), second);
        second.await();

        verifyNoInteractions(retriever);
        assertEquals("custom-model", configs.get(0).getModel());
        assertEquals("https://custom.invalid/v1", configs.get(0).getBaseUrl());
        assertEquals("test-key", configs.get(0).getApiKey());
        assertEquals("面试全文" + MessageContent.PROMPT, configs.get(0).getSystemPrompt());
        assertEquals("fallback-model", configs.get(1).getModel());
        assertNull(configs.get(1).getApiKey(), "上一请求的凭据不能遗留给下一请求");
        assertEquals("精读全文" + MessageContent.PROMPT, configs.get(1).getSystemPrompt());
        assertEquals("信息不足，请补充你的项目职责。", String.join("", first.text));
        assertEquals(0, first.misses.get(), "单文档点评不应触发 RAG 拒答");
        ArgumentCaptor<UsageRecordEntity> rows = ArgumentCaptor.forClass(UsageRecordEntity.class);
        verify(repository, times(2)).insert(rows.capture());
        assertEquals(7L, rows.getAllValues().get(0).getUserId());
        assertEquals(9L, rows.getAllValues().get(0).getSessionId());
        assertEquals("INTERVIEW", rows.getAllValues().get(0).getMode());
        assertEquals(8L, rows.getAllValues().get(1).getUserId());
        assertEquals("KB", rows.getAllValues().get(1).getMode());
    }

    @Test
    void usageStorageFailureDoesNotInterruptRagTextCitationsOrCompletion() throws Exception {
        HybridRetriever retriever = mock(HybridRetriever.class);
        when(retriever.retrieve(anyString(), eq(7L), isNull(), anyInt(), anyDouble(), anyInt()))
                .thenReturn(List.of(KnowledgeChunk.builder().chunkId(1L).documentId(2L)
                        .documentTitle("笔记").content("资料").similarity(0.8).build()));
        ModelPort model = mock(ModelPort.class);
        when(model.stream(any(), anyList())).thenReturn(completedAnswer("回答"));
        UsageRepository repository = mock(UsageRepository.class);
        doThrow(new IllegalStateException("usage storage unavailable")).when(repository).insert(any());
        Recording output = new Recording();

        service(retriever, model, repository).answer("问题", 7L, 9L, output);
        output.await();

        assertEquals("回答", String.join("", output.text));
        assertEquals(1, output.citations.size());
        assertEquals(1, output.completions.get());
        assertTrue(output.errors.isEmpty());
        verify(repository).insert(any());
    }

    @Test
    void modelStreamFailureRemainsAnErrorCallback() throws Exception {
        HybridRetriever retriever = mock(HybridRetriever.class);
        ModelPort model = mock(ModelPort.class);
        when(model.stream(any(), anyList())).thenReturn(subscriber -> subscriber.onSubscribe(new Flow.Subscription() {
            public void request(long n) { subscriber.onError(new IllegalStateException("upstream unavailable")); }
            public void cancel() {}
        }));
        UsageRepository repository = mock(UsageRepository.class);
        Recording output = new Recording();

        service(retriever, model, repository).answerWithSystemPrompt("问题", 7L, 9L, "全文", "KB",
                List.of(), null, new KbChatService.Cancellation(), output);
        output.await();

        assertEquals(1, output.errors.size());
        assertTrue(output.errors.get(0).contains("模型生成失败"));
        assertEquals(0, output.completions.get());
        verifyNoInteractions(repository);
    }

    private static KbChatService service(HybridRetriever retriever, ModelPort model, UsageRepository repository) {
        KnowledgeAnswerService answers = new KnowledgeAnswerService(retriever, new CitationAssembler(), model, 12, 5, 0.45);
        return new KbChatService(new AgentArmoryService(new DefaultArmoryFactory(answers, Map.of())),
                "fallback-model", new UsageCollector(repository), cn.ray.runtime.support.ChatTestSupport.executions());
    }

    private static Flow.Publisher<ModelChunk> completedAnswer(String text) {
        return subscriber -> subscriber.onSubscribe(new Flow.Subscription() {
            private boolean sent;
            public void request(long n) {
                if (sent) return;
                sent = true;
                subscriber.onNext(ModelChunk.builder().content(text).done(true)
                        .usage(ModelChunk.TokenUsage.builder().promptTokens(1).completionTokens(2).totalTokens(3).build()).build());
                subscriber.onComplete();
            }
            public void cancel() {}
        });
    }

    private static final class Recording implements KbChatService.KbStreamCallback {
        final List<String> text = new CopyOnWriteArrayList<>();
        final List<String> errors = new CopyOnWriteArrayList<>();
        final List<CitationAssembler.Citation> citations = new CopyOnWriteArrayList<>();
        final AtomicInteger completions = new AtomicInteger();
        final AtomicInteger misses = new AtomicInteger();
        final CountDownLatch done = new CountDownLatch(1);
        public void onDelta(String delta) { text.add(delta); }
        public void onCitations(List<CitationAssembler.Citation> items) { citations.addAll(items); }
        public void onMiss() { misses.incrementAndGet(); }
        public void onComplete() { completions.incrementAndGet(); done.countDown(); }
        public void onError(String message) { errors.add(message); done.countDown(); }
        void await() throws InterruptedException { assertTrue(done.await(5, TimeUnit.SECONDS)); }
    }
}
