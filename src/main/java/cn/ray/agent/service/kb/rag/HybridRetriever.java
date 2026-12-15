package cn.ray.agent.service.kb.rag;

import cn.ray.agent.client.EmbeddingClient;
import cn.ray.agent.entity.DocumentChunkEntity;
import cn.ray.agent.mapper.DocumentChunkMapper;
import cn.ray.agent.model.RagChunk;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/**
 * 双路混合检索器：CompletableFuture 并行召回（稠密向量 + 稀疏 BM25） + RRF 倒数排名融合。
 *
 * 面试必问 1：为什么要做“向量 + BM25”双路召回？
 *   - 向量擅长语义泛化（搜“怎么防超时”能召回写着“连接池熔断时限”的段落），但对精确专有名词、错误码、缩写（如 `ERR_4029`、`reWriteBatchedInserts`）容易漂移漏检；
 *   - BM25 专治字面精确匹配，两者天然互补。
 *
 * 面试必问 2：为什么用 RRF（1 / (k + rank)）融合，而不直接把 0.5*向量分 + 0.5*BM25分 相加？
 *   - 向量余弦相似度分布在 [0, 1]，而原始 BM25 分数没有上界（可能是 2.1 也可能是 18.6），两边量纲和分布形状完全不同，直接线性相加会被某一路极端高分彻底带偏；
 *   - RRF 只看各路内部的相对名次（k=60 平滑头部差距），完全不受原始分数量纲影响，且任何一路挂掉时另一路可无缝降级兜底。
 */
@Slf4j
@Service
public class HybridRetriever {

    /** RRF 标准平滑常数（Cormack et al., SIGIR 2009 推荐值） */
    public static final double RRF_K = 60.0;

    @FunctionalInterface
    public interface RecallFunction {
        List<RagChunk> recall(String query, int topK, double minScore, Long userId, Collection<String> scopeTags);
    }

    private final RecallFunction semanticRecall;
    private final RecallFunction keywordRecall;
    private final Executor recallExecutor;
    private final MeterRegistry meterRegistry;

    @Autowired
    public HybridRetriever(EmbeddingClient embeddingClient,
                           DocumentChunkMapper chunkMapper,
                           Bm25Searcher bm25Searcher,
                           @Qualifier("ragRecallExecutor") Executor recallExecutor,
                           MeterRegistry meterRegistry) {
        this(
                (query, topK, minScore, userId, scopeTags) -> {
                    float[] queryVec = embeddingClient.embed(query);
                    List<DocumentChunkEntity> rows = chunkMapper.searchByVector(
                            EmbeddingClient.toVectorLiteral(queryVec), userId, topK, minScore, scopeTags);
                    return rows.stream().map(r -> RagChunk.builder()
                            .chunkId(r.getId())
                            .documentId(r.getDocumentId())
                            .documentTitle(r.getDocumentTitle())
                            .content(r.getContent())
                            .chunkIndex(r.getChunkIndex())
                            .similarity(r.getSimilarity() == null ? 0.0 : r.getSimilarity())
                            .build()).toList();
                },
                (query, topK, minScore, userId, scopeTags) -> bm25Searcher.search(query, topK, userId, scopeTags),
                recallExecutor,
                meterRegistry
        );
    }

    /** 供单元测试与离线消融评测灵活替换任意一路召回源 */
    public HybridRetriever(RecallFunction semanticRecall, RecallFunction keywordRecall, Executor recallExecutor) {
        this(semanticRecall, keywordRecall, recallExecutor, new SimpleMeterRegistry());
    }

    /** 供单元测试注入自定义 MeterRegistry 断言召回耗时与降级计数 */
    public HybridRetriever(RecallFunction semanticRecall,
                           RecallFunction keywordRecall,
                           Executor recallExecutor,
                           MeterRegistry meterRegistry) {
        this.semanticRecall = semanticRecall;
        this.keywordRecall = keywordRecall;
        this.recallExecutor = recallExecutor;
        this.meterRegistry = meterRegistry != null ? meterRegistry : new SimpleMeterRegistry();
    }

    public List<RagChunk> retrieve(String query,
                                   Long userId,
                                   Collection<String> scopeTags,
                                   int candidateK,
                                   double minScore,
                                   int fusionTopK) {
        if (query == null || query.isBlank() || candidateK <= 0 || fusionTopK <= 0) {
            return List.of();
        }
        long startMs = System.currentTimeMillis();

        // 双路并行召回：总耗时取决于较慢的一路，而不是两路串行相加；单路异常捕获降级不炸整条链路
        CompletableFuture<List<RagChunk>> semanticFuture = CompletableFuture.supplyAsync(
                () -> safeRecall("语义向量", "dense", semanticRecall, query, candidateK, minScore, userId, scopeTags),
                recallExecutor);
        CompletableFuture<List<RagChunk>> keywordFuture = CompletableFuture.supplyAsync(
                () -> safeRecall("BM25关键词", "bm25", keywordRecall, query, candidateK, minScore, userId, scopeTags),
                recallExecutor);

        List<RagChunk> semanticHits = semanticFuture.join();
        List<RagChunk> keywordHits = keywordFuture.join();

        List<RagChunk> fused = rrfFuse(semanticHits, keywordHits, fusionTopK);
        log.info("[HybridRAG] 语义命中={} BM25命中={} RRF融合后={} 耗时={}ms",
                semanticHits.size(), keywordHits.size(), fused.size(), System.currentTimeMillis() - startMs);
        return fused;
    }

    private List<RagChunk> safeRecall(String label, String pathTag, RecallFunction fn, String query,
                                      int topK, double minScore, Long userId, Collection<String> scopeTags) {
        if (fn == null) {
            return List.of();
        }
        Timer.Sample sample = Timer.start(meterRegistry);
        try {
            List<RagChunk> list = fn.recall(query, topK, minScore, userId, scopeTags);
            return list != null ? list : List.of();
        } catch (Exception e) {
            meterRegistry.counter("rag.recall.degraded", "path", pathTag).increment();
            log.warn("[HybridRAG] {}路召回异常，自动降级为单路结果: {}", label, e.getMessage());
            return List.of();
        } finally {
            sample.stop(meterRegistry.timer("rag.recall.duration", "path", pathTag));
        }
    }

    public static List<RagChunk> rrfFuse(List<RagChunk> semanticHits,
                                         List<RagChunk> keywordHits,
                                         int topK) {
        Map<Long, RagChunk> chunkById = new HashMap<>();
        Map<Long, Double> rrfScores = new HashMap<>();

        for (int rank = 0; rank < semanticHits.size(); rank++) {
            RagChunk c = semanticHits.get(rank);
            chunkById.put(c.getChunkId(), c);
            rrfScores.merge(c.getChunkId(), 1.0 / (RRF_K + rank + 1), Double::sum);
        }

        for (int rank = 0; rank < keywordHits.size(); rank++) {
            RagChunk c = keywordHits.get(rank);
            RagChunk existing = chunkById.get(c.getChunkId());
            if (existing == null) {
                chunkById.put(c.getChunkId(), c);
            } else if (c.getKeywordScore() > existing.getKeywordScore()) {
                // 双路同时命中同一分块时，合并保留其关键词得分，供下游精排识别“双路共识”
                existing.setKeywordScore(c.getKeywordScore());
            }
            rrfScores.merge(c.getChunkId(), 1.0 / (RRF_K + rank + 1), Double::sum);
        }

        return rrfScores.entrySet().stream()
                .sorted((a, b) -> {
                    int cmp = Double.compare(b.getValue(), a.getValue());
                    return cmp != 0 ? cmp : Long.compare(a.getKey(), b.getKey());
                })
                .limit(topK)
                .map(entry -> {
                    RagChunk chunk = chunkById.get(entry.getKey());
                    chunk.setRrfScore(entry.getValue());
                    return chunk;
                })
                .toList();
    }
}
