package cn.ray.application.kb.service.rag;

import cn.ray.domain.knowledge.service.rag.HybridRetriever;

import cn.ray.application.kb.port.DocumentMetaPort;
import cn.ray.domain.knowledge.adapter.port.KeywordSearchPort;
import cn.ray.domain.knowledge.adapter.port.KnowledgeSearchPort;
import cn.ray.domain.knowledge.model.valobj.KnowledgeChunk;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * HybridRetriever（RRF 融合）+ ChunkReranker（多维度重排序）（RAG V2 模块 2 / 4）。
 *
 * 需求：
 * - RRF 只看排名，同一分块被多路命中时应排到更前；
 * - 任一路检索失败/为空时，另一路仍能给出结果（鲁棒性）；
 * - 重排序综合相似度、新鲜度、位置、长度与文档权重。
 */
class HybridRetrieverAndRerankerTest {

    @Test
    void recallsRunConcurrentlyWithTheSameScopeAndFusionHasItsOwnLimit() {
        java.util.concurrent.CountDownLatch bothStarted = new java.util.concurrent.CountDownLatch(2);
        Collection<String> scope = List.of("Java");
        Runnable barrier = () -> {
            bothStarted.countDown();
            try {
                assertTrue(bothStarted.await(3, java.util.concurrent.TimeUnit.SECONDS), "两路应并行启动");
            } catch (InterruptedException e) { throw new AssertionError(e); }
        };
        KnowledgeSearchPort semantic = (query, topK, score, userId, scopes) -> {
            assertEquals(12, topK);
            assertEquals(7L, userId);
            assertEquals(scope, scopes);
            barrier.run();
            return List.of(chunk(1, 1, .9), chunk(2, 1, .8));
        };
        KeywordSearchPort keyword = (query, topK, userId, scopes) -> {
            assertEquals(12, topK);
            assertEquals(7L, userId);
            assertEquals(scope, scopes);
            barrier.run();
            return List.of(chunk(2, 1, 0), chunk(3, 1, 0));
        };
        try (HybridRetriever retriever = new HybridRetriever(semantic, keyword)) {
            List<KnowledgeChunk> fused = retriever.retrieve("线程池", 7L, scope, 12, .45, 1);
            assertEquals(1, fused.size());
            assertEquals(2L, fused.get(0).getChunkId());
        }
    }

    private static KnowledgeChunk chunk(long id, long docId, double similarity) {
        return KnowledgeChunk.builder()
                .chunkId(id).documentId(docId).documentTitle("文档" + docId)
                .content("内容".repeat(20)).similarity(similarity).chunkIndex(0)
                .build();
    }

    private static KnowledgeSearchPort semanticOf(List<KnowledgeChunk> result) {
        return new KnowledgeSearchPort() {
            @Override
            public List<KnowledgeChunk> search(String query, int topK, double minScore, Long userId,
                                               Collection<String> scopeTags) {
                return result;
            }
        };
    }

    private static KeywordSearchPort keywordOf(List<KnowledgeChunk> result) {
        return (query, topK, userId, scopeTags) -> result;
    }

    @Test
    void rrfPromotesChunkHitByBothPaths() {
        // C2 在两路都出现（各排第 2 / 第 1），应超过只在一路排第 1 的 C1
        HybridRetriever retriever = new HybridRetriever(
                semanticOf(List.of(chunk(1, 10, 0.9), chunk(2, 10, 0.8))),
                keywordOf(List.of(chunk(2, 10, 0.7), chunk(3, 10, 0.6))));

        List<KnowledgeChunk> fused = retriever.retrieve("查询", 1L, null, 10, 0.0, 10);

        assertEquals(3, fused.size(), "三块都应保留（RRF 按并集融合）");
        assertEquals(Long.valueOf(2L), fused.get(0).getChunkId(), "两路都命中的块应排第一");
    }

    @Test
    void degradesToSemanticOnlyWhenKeywordPathUnavailable() {
        HybridRetriever retriever = new HybridRetriever(
                semanticOf(List.of(chunk(1, 10, 0.9), chunk(2, 10, 0.8))), null);

        List<KnowledgeChunk> fused = retriever.retrieve("查询", 1L, null, 10, 0.0, 10);

        assertEquals(2, fused.size());
        assertEquals(Long.valueOf(1L), fused.get(0).getChunkId(), "纯语义时保持语义排序");
    }

    @Test
    void keywordResultsSurviveWhenSemanticPathThrows() {
        KnowledgeSearchPort broken = new KnowledgeSearchPort() {
            @Override
            public List<KnowledgeChunk> search(String query, int topK, double minScore, Long userId,
                                               Collection<String> scopeTags) {
                throw new IllegalStateException("向量库不可用");
            }
        };
        HybridRetriever retriever = new HybridRetriever(broken, keywordOf(List.of(chunk(5, 10, 0.9))));

        List<KnowledgeChunk> fused = retriever.retrieve("查询", 1L, null, 10, 0.0, 10);

        assertEquals(1, fused.size(), "一路失败不应让整体检索失败");
        assertEquals(Long.valueOf(5L), fused.get(0).getChunkId());
    }

    @Test
    void blankQueryReturnsEmptyWithoutCallingAnyPath() {
        HybridRetriever retriever = new HybridRetriever(
                semanticOf(List.of(chunk(1, 10, 0.9))), keywordOf(List.of(chunk(1, 10, 0.9))));
        assertTrue(retriever.retrieve("   ", 1L, null, 10, 0.0, 10).isEmpty());
    }

    // ───────────────────────── 重排序 ─────────────────────────

    private static DocumentMetaPort metaOf(Map<Long, DocumentMetaPort.DocumentMeta> metas) {
        return documentIds -> metas;
    }

    @Test
    void rerankPutsHigherSimilarityFirstUnderDefaultWeights() {
        LocalDateTime now = LocalDateTime.now();
        ChunkReranker reranker = new ChunkReranker(metaOf(Map.of(
                10L, new DocumentMetaPort.DocumentMeta(10L, 1.0, now))));

        List<KnowledgeChunk> ranked = reranker.rerank(List.of(
                chunk(1, 10, 0.50), chunk(2, 10, 0.95), chunk(3, 10, 0.70)), 3);

        assertEquals(Long.valueOf(2L), ranked.get(0).getChunkId());
        assertEquals(Long.valueOf(3L), ranked.get(1).getChunkId());
        assertEquals(Long.valueOf(1L), ranked.get(2).getChunkId());
    }

    @Test
    void documentWeightCanOutweighModerateSimilarityGap() {
        LocalDateTime now = LocalDateTime.now();
        ChunkReranker reranker = new ChunkReranker(metaOf(Map.of(
                10L, new DocumentMetaPort.DocumentMeta(10L, 1.0, now),
                20L, new DocumentMetaPort.DocumentMeta(20L, 2.0, now))));

        List<KnowledgeChunk> ranked = reranker.rerank(List.of(
                chunk(1, 10, 0.80),   // 高相似度但普通权重
                chunk(2, 20, 0.70)),  // 稍低相似度但权重 2.0
                2);

        assertEquals(Long.valueOf(2L), ranked.get(0).getChunkId(), "高权重文档应被提升到首位");
    }

    @Test
    void rerankTruncatesToTopK() {
        LocalDateTime now = LocalDateTime.now();
        ChunkReranker reranker = new ChunkReranker(metaOf(Map.of(
                10L, new DocumentMetaPort.DocumentMeta(10L, 1.0, now))));

        List<KnowledgeChunk> ranked = reranker.rerank(List.of(
                chunk(1, 10, 0.9), chunk(2, 10, 0.8), chunk(3, 10, 0.7)), 2);

        assertEquals(2, ranked.size());
    }

    @Test
    void rerankToleratesMissingDocumentMeta() {
        ChunkReranker reranker = new ChunkReranker(metaOf(Map.of()));

        List<KnowledgeChunk> ranked = reranker.rerank(List.of(chunk(1, 99, 0.9)), 5);

        assertEquals(1, ranked.size(), "查不到元数据时应按默认权重继续，而不是抛异常");
    }

    @Test
    void rerankHandlesNullInputAndNullMetaPort() {
        ChunkReranker reranker = new ChunkReranker(null);
        assertTrue(reranker.rerank(null, 5).isEmpty());
        assertEquals(1, reranker.rerank(List.of(chunk(1, 10, 0.9)), 5).size());
    }

    @Test
    void rerankUsesActualDocumentTotalChunksAndCodeExampleIntent() {
        LocalDateTime now = LocalDateTime.now();
        ChunkReranker reranker = new ChunkReranker(metaOf(Map.of(
                10L, new DocumentMetaPort.DocumentMeta(10L, 1.0, now, 100))));

        KnowledgeChunk proseChunk = KnowledgeChunk.builder()
                .chunkId(1L).documentId(10L).documentTitle("Java手册")
                .content("文字描述".repeat(50)).similarity(0.80).chunkIndex(10)
                .chunkType("paragraph").build();
        KnowledgeChunk codeChunk = KnowledgeChunk.builder()
                .chunkId(2L).documentId(10L).documentTitle("Java手册")
                .content("CompletableFuture.supplyAsync(() -> 42);".repeat(8)).similarity(0.79).chunkIndex(10)
                .chunkType("code_block").build();

        List<KnowledgeChunk> ranked = reranker.rerank(
                List.of(proseChunk, codeChunk), "CompletableFuture 代码示例怎么写", 2);
        assertEquals(Long.valueOf(2L), ranked.get(0).getChunkId(), "代码示例查询应优先提升 code_block 分块");
    }

    @Test
    void calibratedBm25AndPhraseAwareRerankerPreventSingleCharNoiseHijackAndPromoteExactPhraseChunk() {
        double weakNoiseKw = cn.ray.runtime.infrastructure.adapter.port.knowledge.BM25SearchAdapter
                .calibrateKeywordScore(1.4, 1.4, 1, 8);
        assertTrue(weakNoiseKw < 0.30, "仅命中 1/8 词项的低分单字噪声不应被归一化为 1.0，实际=" + weakNoiseKw);

        ChunkReranker reranker = new ChunkReranker(null);
        // 即使上游传入未校准 keywordScore=1.0 的无短语重合噪声块，也不得反超真实高余弦语义块
        KnowledgeChunk keywordNoise = KnowledgeChunk.builder()
                .chunkId(101L).documentId(1L).documentTitle("杂项日志")
                .content("散落单字：线，排，时，池。完全无关的行政通知文本。".repeat(8))
                .similarity(0.0).keywordScore(1.0).rrfScore(1.0 / 61).chunkIndex(0).build();
        KnowledgeChunk semanticAnswer = KnowledgeChunk.builder()
                .chunkId(102L).documentId(2L).documentTitle("并发架构")
                .content("阻塞队列积压会导致后续任务等待时间耗尽截止时间，引发假超时。".repeat(6))
                .similarity(0.82).keywordScore(0.0).rrfScore(1.0 / 61).chunkIndex(0).build();

        List<KnowledgeChunk> antiHijack = reranker.rerank(
                List.of(keywordNoise, semanticAnswer), "高并发线程池为什么会出现排队超时", 2);
        assertEquals(Long.valueOf(102L), antiHijack.get(0).getChunkId(), "单字关键词噪声不得劫持真实高语义命中");

        // 同一篇文章多个相近余弦分块中，命中关键双字词组与年份实体的分块应升至首位
        KnowledgeChunk overviewSibling = KnowledgeChunk.builder()
                .chunkId(201L).documentId(3L).documentTitle("维基百科条目")
                .content("该计划旨在推动深空探测技术发展，包含多个阶段的发射任务与轨道试验。".repeat(5))
                .similarity(0.81).keywordScore(0.35).rrfScore(1.0 / 61).chunkIndex(0).build();
        KnowledgeChunk exactSpanSibling = KnowledgeChunk.builder()
                .chunkId(202L).documentId(3L).documentTitle("维基百科条目")
                .content("1998年11月20日，首个核心舱段曙光号功能货舱发射升空并完成入轨对接。".repeat(5))
                .similarity(0.79).keywordScore(0.62).rrfScore(2.0 / 61).chunkIndex(1).build();

        List<KnowledgeChunk> siblingRanked = reranker.rerank(
                List.of(overviewSibling, exactSpanSibling), "曙光号功能货舱是在1998年哪一天发射升空的？", 2);
        assertEquals(Long.valueOf(202L), siblingRanked.get(0).getChunkId(), "双路共识与双字短语/数字精确匹配应战胜泛化导言段");
    }
}
