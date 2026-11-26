package cn.ray.domain.knowledge.service.answer;

import cn.ray.domain.agent.adapter.port.ModelPort;
import cn.ray.domain.agent.model.message.ModelChunk;
import cn.ray.domain.agent.model.message.ModelMessage;
import cn.ray.domain.agent.model.valobj.ModelConfig;
import cn.ray.domain.knowledge.model.valobj.KnowledgeChunk;
import cn.ray.domain.knowledge.service.document.InterviewPrompts;
import cn.ray.domain.knowledge.service.rag.CitationAssembler;
import cn.ray.domain.knowledge.service.rag.HybridRetriever;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class KnowledgeAnswerServiceTest {
    @Test
    void contextualQueryRetrievesWithinSameScopeAndOriginalQuestionReachesModel() throws Exception {
        HybridRetriever retriever = mock(HybridRetriever.class);
        String query = "ReactLoopAgent 如何执行\n它的终止条件有哪些";
        when(retriever.retrieve(query, 7L, List.of("Java"), 12, 0.45, 5))
                .thenReturn(List.of(KnowledgeChunk.builder().chunkId(11L).documentId(2L)
                        .documentTitle("Agent 笔记").content("达到步数上限则结束").similarity(0.8).build()));
        AtomicReference<ModelConfig> config = new AtomicReference<>();
        AtomicReference<List<ModelMessage>> messages = new AtomicReference<>();
        ModelPort model = model(config, messages, "达到步数上限则结束 [1]");
        Recording output = new Recording();

        service(retriever, model).answer("它的终止条件有哪些", query, 7L, List.of("Java"),
                ModelConfig.builder().model("request-model").build(), new KnowledgeCancellation(), output);
        output.await();

        verify(retriever).retrieve(query, 7L, List.of("Java"), 12, 0.45, 5);
        verify(model, times(1)).stream(any(), anyList());
        verify(model, never()).generate(any(), anyList(), any());
        assertTrue(messages.get().get(0).getContent().startsWith("【当前问题】\n它的终止条件有哪些"));
        assertTrue(messages.get().get(0).getContent().contains("ReactLoopAgent 如何执行"));
        assertTrue(config.get().getSystemPrompt().contains("事实和结论必须由本轮检索片段支持"));
        assertEquals(11L, output.citations.get(0).chunkId());
    }

    @Test
    void contextualRetrievalMissStillSkipsModelAndReturnsMiss() throws Exception {
        HybridRetriever retriever = mock(HybridRetriever.class);
        ModelPort model = mock(ModelPort.class);
        Recording output = new Recording();
        service(retriever, model).answer("继续", "无结果主题\n继续", 7L, List.of("Java"),
                ModelConfig.builder().build(), new KnowledgeCancellation(), output);
        output.await();
        assertEquals(1, output.misses.get());
        verifyNoInteractions(model);
    }

    @Test
    void ragKeepsAuthorizedScopeAndProducesCitationsWithoutApplicationProtocol() throws Exception {
        HybridRetriever retriever = mock(HybridRetriever.class);
        when(retriever.retrieve("问题", 7L, List.of("Java"), 12, 0.45, 5))
                .thenReturn(List.of(KnowledgeChunk.builder().chunkId(11L).documentId(2L)
                        .documentTitle("笔记").content("原始资料").similarity(0.8).build()));
        AtomicReference<ModelConfig> called = new AtomicReference<>();
        AtomicReference<List<ModelMessage>> messages = new AtomicReference<>();
        ModelPort model = model(called, messages, "依据资料回答");
        ModelConfig settings = ModelConfig.builder().model("request-model")
                .baseUrl("https://model.invalid/v1").apiKey("test-key").build();
        Recording output = new Recording();

        service(retriever, model).answer(" 问题 ", 7L, List.of("Java"), settings,
                new KnowledgeCancellation(), output);
        output.await();

        verify(retriever).retrieve("问题", 7L, List.of("Java"), 12, 0.45, 5);
        assertEquals("依据资料回答", String.join("", output.text));
        assertEquals(11L, output.citations.get(0).chunkId());
        assertEquals("request-model", called.get().getModel());
        assertEquals("https://model.invalid/v1", called.get().getBaseUrl());
        assertEquals("test-key", called.get().getApiKey());
        assertEquals(0.3, called.get().getTemperature());
        assertTrue(called.get().getSystemPrompt().contains("原始资料"));
        assertFalse(called.get().getSystemPrompt().contains("ray-content"));
        assertEquals(List.of("问题"), messages.get().stream().map(ModelMessage::getContent).toList());
        assertNull(settings.getSystemPrompt(), "核心不得修改调用方配置");
        assertEquals(1, output.completions.get());
        assertEquals(3, output.usages.get(0).getTotalTokens());
    }

    @Test
    void documentAnswerKeepsHistoryAndDoesNotRetrieveOrTreatFeedbackAsRagRefusal() throws Exception {
        HybridRetriever retriever = mock(HybridRetriever.class);
        AtomicReference<ModelConfig> called = new AtomicReference<>();
        AtomicReference<List<ModelMessage>> messages = new AtomicReference<>();
        ModelPort model = model(called, messages, "信息不足，请继续介绍项目中的职责。");
        List<ModelMessage> history = List.of(ModelMessage.builder().role("assistant").content("请介绍项目").build());
        String prompt = InterviewPrompts.interview("简历", "使用Java开发");
        ModelConfig settings = ModelConfig.builder().model("document-model").systemPrompt("\n自定义输出规则").build();
        Recording output = new Recording();

        service(retriever, model).answerDocument(" 我负责接口 ", prompt, history, settings,
                new KnowledgeCancellation(), output);
        output.await();

        verifyNoInteractions(retriever);
        assertEquals("信息不足，请继续介绍项目中的职责。", String.join("", output.text));
        assertEquals(0, output.misses.get());
        assertTrue(output.citations.isEmpty());
        assertEquals(prompt + "\n自定义输出规则", called.get().getSystemPrompt());
        assertEquals(0.7, called.get().getTemperature());
        assertEquals(List.of("请介绍项目", "我负责接口"), messages.get().stream().map(ModelMessage::getContent).toList());
        assertEquals(1, history.size(), "本轮问题不能追加进调用方历史列表");
        assertEquals("\n自定义输出规则", settings.getSystemPrompt());
    }

    @Test
    void cancellationBeforeStartSkipsRetrievalAndModel() {
        HybridRetriever retriever = mock(HybridRetriever.class);
        ModelPort model = mock(ModelPort.class);
        KnowledgeCancellation cancellation = new KnowledgeCancellation();
        cancellation.cancel();

        service(retriever, model).answer("问题", 7L, null, ModelConfig.builder().build(), cancellation, new Recording());

        verifyNoInteractions(retriever, model);
    }

    @Test
    void cancellationStopsSubscriptionAndSuppressesLateOutputAndCompletion() throws Exception {
        HybridRetriever retriever = mock(HybridRetriever.class);
        ModelPort model = mock(ModelPort.class);
        AtomicReference<Flow.Subscriber<? super ModelChunk>> upstream = new AtomicReference<>();
        AtomicBoolean stopped = new AtomicBoolean();
        when(model.stream(any(), anyList())).thenReturn(subscriber -> {
            upstream.set(subscriber);
            subscriber.onSubscribe(new Flow.Subscription() {
                public void request(long n) {}
                public void cancel() { stopped.set(true); }
            });
        });
        Recording output = new Recording();
        KnowledgeCancellation cancellation = new KnowledgeCancellation();
        AtomicInteger cleanup = new AtomicInteger();
        cancellation.onCancel(cleanup::incrementAndGet);
        service(retriever, model).answerDocument("问题", "全文", List.of(), ModelConfig.builder().build(), cancellation, output);

        cancellation.cancel();
        cancellation.cancel();
        upstream.get().onNext(ModelChunk.builder().content("迟到内容").done(true).build());
        upstream.get().onComplete();

        assertTrue(stopped.get());
        assertEquals(1, cleanup.get());
        assertFalse(output.done.await(100, TimeUnit.MILLISECONDS));
        assertTrue(output.text.isEmpty());
        assertTrue(output.usages.isEmpty());
    }

    private static KnowledgeAnswerService service(HybridRetriever retriever, ModelPort model) {
        return new KnowledgeAnswerService(retriever, new CitationAssembler(), model, 12, 5, 0.45);
    }

    @Test void selectedDocumentFiltersAuthorizedCandidatesBeforeBuildingThePrompt() throws Exception {
        var retriever = mock(HybridRetriever.class);
        when(retriever.retrieve("问题", 7L, List.of("Java"), 12, .45, 12)).thenReturn(List.of(
                KnowledgeChunk.builder().documentId(11L).chunkId(1L).documentTitle("其他资料").content("无关正文").build(),
                KnowledgeChunk.builder().documentId(22L).chunkId(2L).documentTitle("所选资料").content("目标正文").build()));
        var config = new AtomicReference<ModelConfig>();
        var messages = new AtomicReference<List<ModelMessage>>();
        var output = new Recording();
        service(retriever, model(config, messages, "依据资料回答")).answer("问题", 7L, List.of("Java"),
                ModelConfig.builder().retrievalDocumentId(22L).build(), new KnowledgeCancellation(), output);
        output.await();
        assertEquals(List.of(22L), output.citations.stream().map(CitationAssembler.Citation::documentId).toList());
        assertTrue(config.get().getSystemPrompt().contains("目标正文"));
        assertFalse(config.get().getSystemPrompt().contains("无关正文"));
    }

    @Test void missingSelectedDocumentDoesNotFallBackToAnotherDocument() throws Exception {
        var retriever = mock(HybridRetriever.class);
        when(retriever.retrieve("问题", 7L, List.of("Java"), 12, .45, 12)).thenReturn(List.of(
                KnowledgeChunk.builder().documentId(11L).chunkId(1L).documentTitle("其他资料").content("无关正文").build()));
        var model = mock(ModelPort.class);
        var output = new Recording();
        service(retriever, model).answer("问题", 7L, List.of("Java"),
                ModelConfig.builder().retrievalDocumentId(22L).build(), new KnowledgeCancellation(), output);
        output.await();
        assertEquals(1, output.misses.get());
        assertTrue(output.citations.isEmpty());
        verifyNoInteractions(model);
    }

    @Test void answerDocumentTrimsHistoryAndTruncatesOversizedDocumentWithinBudget() throws Exception {
        HybridRetriever retriever = mock(HybridRetriever.class);
        AtomicReference<ModelConfig> config = new AtomicReference<>();
        AtomicReference<List<ModelMessage>> messages = new AtomicReference<>();
        ModelPort model = model(config, messages, "精简总结");
        // contextWindowTokens=2250, maxTokens=2048 -> inputBudget=202 Token
        KnowledgeAnswerService budgeted = new KnowledgeAnswerService(
                retriever, new CitationAssembler(), model, 12, 5, 0.45, 2250);
        List<ModelMessage> history = List.of(
                ModelMessage.builder().role("user").content("第一轮历史问题".repeat(15)).build(),
                ModelMessage.builder().role("assistant").content("第一轮历史回答".repeat(15)).build()
        );
        Recording output = new Recording();

        budgeted.answerDocument("总结要点", "文档正文内容。".repeat(80), history,
                ModelConfig.builder().systemPrompt("仅输出条目。").build(),
                new KnowledgeCancellation(), output);
        output.await();

        assertEquals(List.of("精简总结"), output.text);
        assertEquals(1, messages.get().size(), "超预算时应先丢弃旧历史轮次");
        assertTrue(config.get().getSystemPrompt().contains("文档内容过长"));
        assertTrue(config.get().getSystemPrompt().endsWith("仅输出条目。"));
        assertTrue(cn.ray.domain.agent.service.react.ContextWindow.estimateConfig(config.get())
                + cn.ray.domain.agent.service.react.ContextWindow.estimateMessages(messages.get()) <= 202);
    }

    @Test void groundedCitationWithPartialInsufficientInfoIsNotMisclassifiedAsMiss() throws Exception {
        HybridRetriever retriever = mock(HybridRetriever.class);
        when(retriever.retrieve("问题", 7L, List.of(), 12, 0.45, 5))
                .thenReturn(List.of(KnowledgeChunk.builder().chunkId(11L).documentId(2L)
                        .documentTitle("资料").content("核心原理").similarity(0.8).build()));
        AtomicReference<ModelConfig> config = new AtomicReference<>();
        AtomicReference<List<ModelMessage>> messages = new AtomicReference<>();
        String partialAnswer = "依据资料 [1] 核心原理已明确，其余细节当前信息不足以展开。";
        Recording output = new Recording();

        service(retriever, model(config, messages, partialAnswer)).answer("问题", 7L, List.of(),
                ModelConfig.builder().build(), new KnowledgeCancellation(), output);
        output.await();

        assertEquals(0, output.misses.get());
        assertEquals(partialAnswer, String.join("", output.text));
    }

    @Test void implicitSingleDocumentNarrowingWidensToAuthorizedScopeWhenCurrentDocumentMisses() throws Exception {
        var retriever = mock(HybridRetriever.class);
        String contextualWithDocHint = "讲解 Spring 事务\n【当前资料】事务传播\n那它的底层动态代理怎么切入";
        String strippedWidenedQuery = "讲解 Spring 事务\n那它的底层动态代理怎么切入";
        when(retriever.retrieve(contextualWithDocHint, 7L, List.of("Java"), 12, .45, 12, 22L)).thenReturn(List.of());
        when(retriever.retrieve(contextualWithDocHint, 7L, List.of("Java"), 12, .45, 12)).thenReturn(List.of());
        when(retriever.retrieve(strippedWidenedQuery, 7L, List.of("Java"), 12, .45, 5)).thenReturn(List.of(
                KnowledgeChunk.builder().documentId(33L).chunkId(9L).documentTitle("Spring AOP 原理")
                        .content("基于 JDK 动态代理或 CGLIB 织入切面").similarity(0.91).build()));
        var config = new AtomicReference<ModelConfig>();
        var messages = new AtomicReference<List<ModelMessage>>();
        var output = new Recording();

        service(retriever, model(config, messages, "通过动态代理织入 [1]")).answer(
                "那它的底层动态代理怎么切入", contextualWithDocHint, 7L, List.of("Java"),
                ModelConfig.builder().retrievalDocumentId(22L).retrievalDocumentFallback(true).build(),
                new KnowledgeCancellation(), output);
        output.await();

        assertEquals(0, output.misses.get(), "隐式单文档收窄 0 命中时应回退授权范围召回同域兄弟文档");
        assertEquals(List.of(33L), output.citations.stream().map(CitationAssembler.Citation::documentId).toList());
        assertTrue(config.get().getSystemPrompt().contains("基于 JDK 动态代理或 CGLIB 织入切面"));
    }

    @Test void refusalDetectedInsideStreamProbeEmitsMissWithoutLeakingStaleCitations() throws Exception {
        HybridRetriever retriever = mock(HybridRetriever.class);
        when(retriever.retrieve("无关问题", 7L, List.of("Java"), 12, 0.45, 5))
                .thenReturn(List.of(KnowledgeChunk.builder().chunkId(88L).documentId(5L)
                        .documentTitle("低相关资料").content("不相关正文").similarity(0.46).build()));
        AtomicReference<ModelConfig> called = new AtomicReference<>();
        AtomicReference<List<ModelMessage>> messages = new AtomicReference<>();
        Recording output = new Recording();

        service(retriever, model(called, messages, "抱歉，根据提供的资料，知识库中没有相关内容。"))
                .answer("无关问题", 7L, List.of("Java"), ModelConfig.builder().build(), new KnowledgeCancellation(), output);
        output.await();

        assertEquals(1, output.misses.get(), "模型在探测窗口内明确拒答时应触发 onMiss");
        assertTrue(output.citations.isEmpty(), "触发 onMiss 时不得提前下发或残留无关引用卡片");
        assertTrue(String.join("", output.text).contains("【未命中】"));
    }

    private static ModelPort model(AtomicReference<ModelConfig> called,
                                   AtomicReference<List<ModelMessage>> messages, String answer) {
        ModelPort model = mock(ModelPort.class);
        when(model.stream(any(), anyList())).thenAnswer(invocation -> {
            called.set(invocation.getArgument(0));
            messages.set(invocation.getArgument(1));
            return (Flow.Publisher<ModelChunk>) subscriber -> subscriber.onSubscribe(new Flow.Subscription() {
                private boolean sent;
                public void request(long n) {
                    if (sent) return;
                    sent = true;
                    subscriber.onNext(ModelChunk.builder().content(answer).done(true)
                            .usage(ModelChunk.TokenUsage.builder().promptTokens(1).completionTokens(2).totalTokens(3).build()).build());
                    subscriber.onComplete();
                }
                public void cancel() {}
            });
        });
        return model;
    }

    private static final class Recording implements KnowledgeStreamCallback {
        final List<String> text = new CopyOnWriteArrayList<>();
        final List<CitationAssembler.Citation> citations = new CopyOnWriteArrayList<>();
        final List<ModelChunk.TokenUsage> usages = new CopyOnWriteArrayList<>();
        final AtomicInteger completions = new AtomicInteger();
        final AtomicInteger misses = new AtomicInteger();
        final CountDownLatch done = new CountDownLatch(1);
        public void onDelta(String delta) { text.add(delta); }
        public void onCitations(List<CitationAssembler.Citation> items) { citations.addAll(items); }
        public void onUsage(ModelChunk.TokenUsage usage) { usages.add(usage); }
        public void onMiss() { misses.incrementAndGet(); }
        public void onComplete() { completions.incrementAndGet(); done.countDown(); }
        public void onError(String message) { text.add("错误:" + message); done.countDown(); }
        void await() throws InterruptedException { assertTrue(done.await(5, TimeUnit.SECONDS)); }
    }
}
