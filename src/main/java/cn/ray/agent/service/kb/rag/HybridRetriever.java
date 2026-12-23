package cn.ray.agent.service.kb.rag;

import cn.ray.agent.client.EmbeddingClient;
import cn.ray.agent.entity.DocumentChunkEntity;
import cn.ray.agent.mapper.DocumentChunkMapper;
import cn.ray.agent.model.LlmMessage;
import cn.ray.agent.model.RagChunk;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 统一混合检索引擎：对外提供一站式“作用域归约 -> 双路并行召回（向量 + BM25）-> RRF 融合 -> 文档元信息富化与精排 -> 引用卡片组装”。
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
    public static final int DEFAULT_CANDIDATE_K = 12;
    public static final int DEFAULT_TOP_K = 5;
    public static final double DEFAULT_MIN_SCORE = 0.45;

    @FunctionalInterface
    public interface RecallFunction {
        List<RagChunk> recall(String query, int topK, double minScore, Long userId, Collection<String> scopeTags);
    }

    @FunctionalInterface
    public interface DocMetaLoader {
        Map<Long, DocumentChunkMapper.DocMetaRow> load(Set<Long> documentIds);
    }

    public record RetrievalRequest(
            String query,
            Long userId,
            String sessionScope,
            String requestedTag,
            Integer topK,
            Integer candidateK,
            Double minScore,
            boolean rerank
    ) {
        public static RetrievalRequest of(String query, Long userId, String scopeTag) {
            return new RetrievalRequest(query, userId, scopeTag, null, null, null, null, true);
        }

        public static RetrievalRequest of(String query, Long userId, String sessionScope, String requestedTag, Integer topK) {
            return new RetrievalRequest(query, userId, sessionScope, requestedTag, topK, null, null, true);
        }

        public static RetrievalRequest forEvaluation(String query, int candidateK, int topK, boolean rerank) {
            return new RetrievalRequest(query, 1L, null, null, topK, candidateK, 0.0, rerank);
        }
    }

    public record RetrievalResult(List<RagChunk> chunks, List<LlmMessage.CitationItem> citations) {
        public static RetrievalResult empty() {
            return new RetrievalResult(List.of(), List.of());
        }

        public boolean isEmpty() {
            return chunks == null || chunks.isEmpty();
        }
    }

    private final RecallFunction semanticRecall;
    private final RecallFunction keywordRecall;
    private final DocMetaLoader docMetaLoader;
    private final ChunkReranker reranker;
    private final Executor recallExecutor;
    private final MeterRegistry meterRegistry;
    private final int defaultCandidateK;
    private final int defaultTopK;
    private final double defaultMinScore;

    @Autowired
    public HybridRetriever(EmbeddingClient embeddingClient,
                           DocumentChunkMapper chunkMapper,
                           Bm25Searcher bm25Searcher,
                           @Qualifier("ragRecallExecutor") Executor recallExecutor,
                           MeterRegistry meterRegistry,
                           @Value("${rag.candidate-k:12}") int defaultCandidateK,
                           @Value("${rag.top-k:5}") int defaultTopK,
                           @Value("${rag.min-score:0.45}") double defaultMinScore) {
        this(
                (query, topK, minScore, userId, scopeTags) -> {
                    float[] queryVec = embeddingClient.embed(query);
                    List<DocumentChunkEntity> rows = chunkMapper.searchByVector(
                            DocumentChunkMapper.toVectorLiteral(queryVec), userId, topK, minScore, scopeTags);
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
                docIds -> loadDocMetas(chunkMapper, docIds),
                recallExecutor,
                meterRegistry,
                defaultCandidateK,
                defaultTopK,
                defaultMinScore
        );
    }

    /** 供单元测试与离线消融评测灵活替换任意一路召回源 */
    public HybridRetriever(RecallFunction semanticRecall, RecallFunction keywordRecall, Executor recallExecutor) {
        this(semanticRecall, keywordRecall, ids -> Map.of(), recallExecutor, new SimpleMeterRegistry(),
                DEFAULT_CANDIDATE_K, DEFAULT_TOP_K, DEFAULT_MIN_SCORE);
    }

    /** 供单元测试注入自定义 MeterRegistry 断言召回耗时与降级计数 */
    public HybridRetriever(RecallFunction semanticRecall,
                           RecallFunction keywordRecall,
                           Executor recallExecutor,
                           MeterRegistry meterRegistry) {
        this(semanticRecall, keywordRecall, ids -> Map.of(), recallExecutor, meterRegistry,
                DEFAULT_CANDIDATE_K, DEFAULT_TOP_K, DEFAULT_MIN_SCORE);
    }

    public HybridRetriever(RecallFunction semanticRecall,
                           RecallFunction keywordRecall,
                           DocMetaLoader docMetaLoader,
                           Executor recallExecutor,
                           MeterRegistry meterRegistry,
                           int defaultCandidateK,
                           int defaultTopK,
                           double defaultMinScore) {
        this.semanticRecall = semanticRecall;
        this.keywordRecall = keywordRecall;
        this.docMetaLoader = docMetaLoader != null ? docMetaLoader : ids -> Map.of();
        this.reranker = new ChunkReranker();
        this.recallExecutor = recallExecutor;
        this.meterRegistry = meterRegistry != null ? meterRegistry : new SimpleMeterRegistry();
        this.defaultCandidateK = defaultCandidateK > 0 ? defaultCandidateK : DEFAULT_CANDIDATE_K;
        this.defaultTopK = defaultTopK > 0 ? defaultTopK : DEFAULT_TOP_K;
        this.defaultMinScore = defaultMinScore >= 0 ? defaultMinScore : DEFAULT_MIN_SCORE;
    }

    /**
     * 统一检索入口：完成参数默认值兜底、租户标签作用域解析、双路并行召回、RRF 融合、可选多特征精排及引用卡片组装。
     */
    public RetrievalResult search(RetrievalRequest request) {
        if (request == null || request.query() == null || request.query().isBlank()) {
            return RetrievalResult.empty();
        }
        String query = request.query().trim();
        int effectiveTopK = (request.topK() != null && request.topK() > 0) ? request.topK() : defaultTopK;
        int baseCandidateK = (request.candidateK() != null && request.candidateK() > 0) ? request.candidateK() : defaultCandidateK;
        int effectiveCandidateK = Math.max(effectiveTopK, baseCandidateK);
        double effectiveMinScore = (request.minScore() != null && request.minScore() >= 0) ? request.minScore() : defaultMinScore;
        Collection<String> scopeTags = resolveScopeTags(request.sessionScope(), request.requestedTag());

        long startMs = System.currentTimeMillis();

        // 双路并行召回：总耗时取决于较慢的一路，而不是两路串行相加；单路异常捕获降级不炸整条链路
        CompletableFuture<List<RagChunk>> semanticFuture = CompletableFuture.supplyAsync(
                () -> safeRecall("语义向量", "dense", semanticRecall, query, effectiveCandidateK, effectiveMinScore, request.userId(), scopeTags),
                recallExecutor);
        CompletableFuture<List<RagChunk>> keywordFuture = CompletableFuture.supplyAsync(
                () -> safeRecall("BM25关键词", "bm25", keywordRecall, query, effectiveCandidateK, effectiveMinScore, request.userId(), scopeTags),
                recallExecutor);

        List<RagChunk> semanticHits = semanticFuture.join();
        List<RagChunk> keywordHits = keywordFuture.join();

        int fusionLimit = request.rerank() ? effectiveCandidateK : effectiveTopK;
        List<RagChunk> fused = rrfFuse(semanticHits, keywordHits, fusionLimit);
        List<RagChunk> finalChunks = fused;
        if (request.rerank() && !fused.isEmpty()) {
            Map<Long, DocumentChunkMapper.DocMetaRow> metas = safeLoadDocMetas(fused);
            finalChunks = reranker.rerank(fused, query, effectiveTopK, metas);
        }

        log.info("[HybridRAG] 语义命中={} BM25命中={} RRF融合后={} 最终返回={} rerank={} 耗时={}ms",
                semanticHits.size(), keywordHits.size(), fused.size(), finalChunks.size(),
                request.rerank(), System.currentTimeMillis() - startMs);
        return new RetrievalResult(finalChunks, buildCitations(finalChunks));
    }

    /**
     * 作用域安全规约：会话若已限定 scopeTag，严禁调用参数（如模型传入 tag）放宽范围；
     * 仅当会话未限定（null / 空 / ALL）时，才允许使用 requestedTag 进一步细化。
     */
    static Collection<String> resolveScopeTags(String sessionScope, String requestedTag) {
        if (sessionScope != null && !sessionScope.isBlank() && !"ALL".equalsIgnoreCase(sessionScope.trim())) {
            return List.of(sessionScope.trim());
        }
        if (requestedTag != null && !requestedTag.isBlank() && !"ALL".equalsIgnoreCase(requestedTag.trim())) {
            return List.of(requestedTag.trim());
        }
        return List.of();
    }

    private Map<Long, DocumentChunkMapper.DocMetaRow> safeLoadDocMetas(List<RagChunk> chunks) {
        Set<Long> docIds = chunks.stream()
                .map(RagChunk::getDocumentId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        if (docIds.isEmpty()) {
            return Map.of();
        }
        try {
            Map<Long, DocumentChunkMapper.DocMetaRow> loaded = docMetaLoader.load(docIds);
            return loaded != null ? loaded : Map.of();
        } catch (Exception e) {
            log.debug("[HybridRAG] 文档元信息加载降级跳过: {}", e.getMessage());
            return Map.of();
        }
    }

    private static Map<Long, DocumentChunkMapper.DocMetaRow> loadDocMetas(DocumentChunkMapper chunkMapper,
                                                                          Set<Long> docIds) {
        if (chunkMapper == null || docIds == null || docIds.isEmpty()) {
            return Map.of();
        }
        return chunkMapper.findDocMetas(docIds).stream()
                .collect(Collectors.toMap(DocumentChunkMapper.DocMetaRow::documentId, Function.identity(), (a, b) -> a));
    }

    private static List<LlmMessage.CitationItem> buildCitations(List<RagChunk> chunks) {
        if (chunks == null || chunks.isEmpty()) {
            return List.of();
        }
        List<LlmMessage.CitationItem> citations = new ArrayList<>(chunks.size());
        for (int i = 0; i < chunks.size(); i++) {
            RagChunk chunk = chunks.get(i);
            citations.add(LlmMessage.CitationItem.builder()
                    .index(i + 1)
                    .documentId(chunk.getDocumentId())
                    .chunkId(chunk.getChunkId())
                    .title(chunk.getDocumentTitle())
                    .content(chunk.getContent())
                    .similarity(chunk.getSimilarity() > 0 ? chunk.getSimilarity() : chunk.getRerankScore())
                    .build());
        }
        return citations;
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
