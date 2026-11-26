package cn.ray.application.kb.service.answer;

import cn.ray.domain.knowledge.service.rag.CitationAssembler;
import cn.ray.domain.knowledge.service.answer.KnowledgeAnswerService;
import cn.ray.domain.agent.service.armory.AgentArmoryService;
import cn.ray.domain.agent.service.armory.factory.DefaultArmoryFactory;
import cn.ray.domain.knowledge.service.rag.HybridRetriever;

import cn.ray.application.usage.model.UsageRecordEntity;
import cn.ray.application.usage.port.UsageRepository;
import cn.ray.application.usage.service.UsageCollector;
import cn.ray.domain.agent.model.message.ModelChunk;
import cn.ray.domain.agent.model.valobj.ModelConfig;
import cn.ray.domain.agent.model.message.ModelMessage;
import cn.ray.domain.knowledge.adapter.port.KnowledgeSearchPort;
import cn.ray.domain.agent.adapter.port.ModelPort;
import cn.ray.domain.knowledge.model.valobj.KnowledgeChunk;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.SubmissionPublisher;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * KbChatService 固定管线 + 探测窗口（streamWithProbe）特征测试（审计遗留盲区补齐）。
 *
 * 用脚本化 ModelPort / KnowledgeSearchPort 驱动真实管线，覆盖三条路径：
 * 拒答模板命中即短路（不透出上游长篇拒答）；
 * 正常回答越过 120 字符探测窗后透传并旁路记 usage；
 * 全部候选未命中走「双出口」文案且不调 LLM。
 * SubmissionPublisher 异步投递，断言一律以 onComplete 倒闭锁收口。
 */
class KbChatServiceTest {

    private static class ScriptedModelPort implements ModelPort {
        private final List<List<ModelChunk>> scripts = new CopyOnWriteArrayList<>();
        int streamCalls;
        volatile boolean cancelled;

        void enqueue(List<ModelChunk> chunks) {
            scripts.add(chunks);
        }

        @Override
        public java.util.concurrent.Flow.Publisher<ModelChunk> stream(
                ModelConfig config, List<ModelMessage> messages) {
            streamCalls++;
            List<ModelChunk> script = scripts.remove(0);
            // 同步投递：request() 内发完并 onComplete（SubmissionPublisher 无订阅者时
            // 会丢弃 submit 的条目，不适合做脚本桩）
            return subscriber -> subscriber.onSubscribe(new java.util.concurrent.Flow.Subscription() {
                @Override
                public void request(long n) {
                    for (ModelChunk c : script) {
                        subscriber.onNext(c);
                    }
                    subscriber.onComplete();
                }

                @Override
                public void cancel() {
                    cancelled = true;
                }
            });
        }

        @Override
        public String generate(ModelConfig config, List<ModelMessage> messages) {
            throw new UnsupportedOperationException("本测试不涉及 generate");
        }
    }

    /** 按 minScore 区分主检索（>0）与低分卡片兜底（==0）两档脚本 */
    private static final class ScriptedSearchPort implements KnowledgeSearchPort {
        List<KnowledgeChunk> mainHits = List.of();
        List<KnowledgeChunk> lowCards = List.of();
        final List<Double> minScores = new CopyOnWriteArrayList<>();

        @Override
        public List<KnowledgeChunk> search(String query, int topK, double minScore, Long userId,
                                           java.util.Collection<String> scopeTags) {
            minScores.add(minScore);
            return minScore <= 0.0 ? lowCards : mainHits;
        }
    }

    private static final class RecordingUsageRepo implements UsageRepository {
        final List<UsageRecordEntity> rows = new CopyOnWriteArrayList<>();

        @Override
        public void insert(UsageRecordEntity r) {
            rows.add(r);
        }

        @Override
        public List<java.util.Map<String, Object>> dailyAggregate(int days) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<java.util.Map<String, Object>> byUser(int days) {
            throw new UnsupportedOperationException();
        }

        @Override
        public java.util.Map<String, Object> summary(int days) {
            throw new UnsupportedOperationException();
        }
    }

    private static final class RecordingCallback implements KbChatService.KbStreamCallback {
        final List<String> deltas = new CopyOnWriteArrayList<>();
        final List<CitationAssembler.Citation> citations = new CopyOnWriteArrayList<>();
        final CountDownLatch completed = new CountDownLatch(1);
        /** 是否收到过「未命中」信号（前端据此渲染转智能问答 / 全库再搜的双出口） */
        volatile boolean missed;

        @Override
        public void onDelta(String content) {
            deltas.add(content);
        }

        @Override
        public void onCitations(List<CitationAssembler.Citation> items) {
            citations.addAll(items);
        }

        @Override
        public void onMiss() {
            missed = true;
        }

        @Override
        public void onComplete() {
            completed.countDown();
        }

        void await() throws InterruptedException {
            assertTrue(completed.await(10, TimeUnit.SECONDS), "10s 内管线未完成");
        }
    }

    private static KnowledgeChunk chunk(Long docId, String content, double similarity) {
        return KnowledgeChunk.builder()
                .chunkId(docId * 10).documentId(docId).documentTitle("文档" + docId)
                .content(content).similarity(similarity).build();
    }

    private static KbChatService service(ScriptedModelPort port, ScriptedSearchPort search,
                                         RecordingUsageRepo usageRepo) {
        KnowledgeAnswerService answers = new KnowledgeAnswerService(
                new HybridRetriever(search, null), new CitationAssembler(), port, 12, 5, 0.45);
        return new KbChatService(new AgentArmoryService(new DefaultArmoryFactory(answers, Map.of())),
                "test-model", new UsageCollector(usageRepo), cn.ray.runtime.support.ChatTestSupport.executions());
    }

    @Test
    void refusalTemplateShortCircuitsBeforeFullUpstreamAnswer() throws Exception {
        ScriptedModelPort port = new ScriptedModelPort();
        ScriptedSearchPort search = new ScriptedSearchPort();
        search.mainHits = List.of(chunk(1L, "命中片段", 0.8));
        String longUpstreamRefusal = "抱歉，在当前知识库中没有检索到与该问题相关的内容。" + "补充话术".repeat(80);
        port.enqueue(List.of(
                ModelChunk.builder().content(longUpstreamRefusal).build(),
                ModelChunk.builder().done(true).finishReason("stop").build()));
        RecordingCallback callback = new RecordingCallback();

        service(port, search, new RecordingUsageRepo())
                .answer("知识库里有什么", 1L, 1L, null, List.of(), callback);
        callback.await();

        assertEquals(1, callback.deltas.size(), "拒答命中应整体替换为固定模板，不透出上游长文");
        assertTrue(callback.deltas.get(0).contains("没有检索到"));
        assertTrue(callback.deltas.get(0).length() < 200,
                () -> "模板被上游长文污染: " + callback.deltas.get(0).length());
    }

    @Test
    void passthroughAfterProbeWindowKeepsContentAndRecordsUsage() throws Exception {
        ScriptedModelPort port = new ScriptedModelPort();
        ScriptedSearchPort search = new ScriptedSearchPort();
        search.mainHits = List.of(chunk(1L, "命中片段", 0.8));
        String partA = "甲".repeat(60);
        String partB = "乙".repeat(70);
        port.enqueue(List.of(
                ModelChunk.builder().content(partA).build(),
                ModelChunk.builder().content(partB).build(),
                ModelChunk.builder().done(true).finishReason("stop")
                        .usage(ModelChunk.TokenUsage.builder()
                                .promptTokens(1).completionTokens(2).totalTokens(3).build())
                        .build()));
        RecordingCallback callback = new RecordingCallback();
        RecordingUsageRepo usageRepo = new RecordingUsageRepo();

        service(port, search, usageRepo)
                .answer("这个问题足够长可以越过探测窗口", 1L, 1L, null, List.of(), callback);
        callback.await();

        assertEquals(partA + partB, String.join("", callback.deltas),
                "透传后内容必须一字不差");
        assertEquals(1, usageRepo.rows.size());
        assertEquals("KB", usageRepo.rows.get(0).getMode());
        assertEquals(3, usageRepo.rows.get(0).getTotalTokens());
    }

    /** 推理模型先发只有 phase 的空块：不能被当成拒答，正文到达后仍要正常透传。 */
    @Test
    void thinkingOnlyChunkDoesNotTriggerFalseMiss() throws Exception {
        ScriptedModelPort port = new ScriptedModelPort();
        ScriptedSearchPort search = new ScriptedSearchPort();
        search.mainHits = List.of(chunk(1L, "命中片段", 0.8));
        port.enqueue(List.of(
                ModelChunk.builder().phase("thinking").build(),
                ModelChunk.builder().content("根据[1]，答案是 42。").build(),
                ModelChunk.builder().done(true).finishReason("stop").build()));
        RecordingCallback callback = new RecordingCallback();

        service(port, search, new RecordingUsageRepo())
                .answer("答案是什么", 1L, 1L, null, List.of(), callback);
        callback.await();

        assertFalse(callback.missed, "空 phase 块不能触发未命中");
        assertEquals("根据[1]，答案是 42。", String.join("", callback.deltas));
        assertEquals(1, callback.citations.size(), "正常回答应下发引用");
    }

    @Test
    void allCandidatesMissFallsBackToDoubleExitWithoutLlm() throws Exception {
        ScriptedModelPort port = new ScriptedModelPort();
        ScriptedSearchPort search = new ScriptedSearchPort();
        search.mainHits = List.of();
        search.lowCards = List.of(chunk(1L, "低分卡1", 0.2), chunk(2L, "低分卡2", 0.1));
        RecordingCallback callback = new RecordingCallback();

        service(port, search, new RecordingUsageRepo())
                .answer("不存在的概念", 1L, 1L, null, List.of(), callback);
        callback.await();

        assertEquals(0, port.streamCalls, "未命中不得调用 LLM");
        assertTrue(callback.citations.isEmpty(), "未命中不再用低分片段充当引用");
        assertEquals(1, callback.deltas.size());
        assertTrue(callback.deltas.get(0).contains("未命中"));
        assertTrue(callback.missed, "未命中必须显式通知前端（前端不再靠相似度反推）");
        assertEquals(List.of(0.45), search.minScores, "只召回一次，不追加低阈值检索");
    }

    /**
     * 检索返回了分块、但模型自己判定"资料里没有"——这条路径（拒答探测）同样要发未命中信号。
     *
     * <p>少了它就会出现：用户看到拒答文案却没有跳转出口（前端此前靠相似度判断，
     * 而命中的分块相似度可能并不低，判不出未命中）。
     */
    @Test
    void modelRefusalAlsoSignalsMissSoUserGetsDoubleExit() throws Exception {
        ScriptedModelPort port = new ScriptedModelPort();
        port.enqueue(List.of(ModelChunk.builder()
                .content("知识库中没有相关内容。")
                .done(true)
                .build()));
        ScriptedSearchPort search = new ScriptedSearchPort();
        search.mainHits = List.of(chunk(1L, "看似相关但答不了", 0.55));
        RecordingCallback callback = new RecordingCallback();

        service(port, search, new RecordingUsageRepo())
                .answer("库里其实答不了的问题", 1L, 1L, null, List.of(), callback);
        callback.await();

        assertEquals(1, port.streamCalls, "检索命中会调用模型");
        assertTrue(callback.missed, "模型拒答等同于未命中，必须通知前端显示跳转出口");
        assertTrue(callback.deltas.get(0).contains("没有检索到"), "拒答应被换成简短模板");
    }

    @Test
    void cancellationPropagatesToActiveModelSubscription() {
        ScriptedModelPort port = new ScriptedModelPort() {
            @Override
            public java.util.concurrent.Flow.Publisher<ModelChunk> stream(
                    ModelConfig config, List<ModelMessage> messages) {
                streamCalls++;
                return subscriber -> subscriber.onSubscribe(new java.util.concurrent.Flow.Subscription() {
                    @Override
                    public void request(long n) {
                    }

                    @Override
                    public void cancel() {
                        cancelled = true;
                    }
                });
            }
        };
        ScriptedSearchPort search = new ScriptedSearchPort();
        search.mainHits = List.of(chunk(1L, "命中片段", 0.8));
        KbChatService.Cancellation cancellation = new KbChatService.Cancellation();

        service(port, search, new RecordingUsageRepo()).answer(
                "需要取消的回答", 1L, 1L, null, List.of(), null,
                cancellation, new RecordingCallback());
        cancellation.cancel();

        assertTrue(port.cancelled, "取消句柄必须传播到模型订阅");
    }
}
