package cn.ray.domain.knowledge.service.rag;

import cn.ray.domain.knowledge.model.valobj.KnowledgeChunk;
import cn.ray.domain.knowledge.adapter.port.KnowledgeSearchPort;
import cn.ray.domain.knowledge.adapter.port.KeywordSearchPort;
import lombok.extern.slf4j.Slf4j;

import java.util.*;
import java.util.stream.Collectors;
import java.util.concurrent.*;

/**
 * 混合检索器 - RRF（Reciprocal Rank Fusion）融合多路检索
 *
 * <p>先使用语义向量检索和 BM25 关键词检索召回候选，再由 RRF 融合两路排名。
 * RRF 融合排名，不直接相加向量相似度与 BM25 原始分数。
 *
 * <p>RRF 公式（Cormack 等 2009）：
 * <pre>
 *   RRFscore(d) = Σ_r 1 / (k + rank_r(d))
 *   其中 k 通常取 60，rank 从 1 开始
 * </pre>
 *
 * <p>RRF 仍有平滑参数 k（当前取 60）；任一路失败时保留另一路结果。
 */
@Slf4j
public class HybridRetriever implements AutoCloseable {

    /** RRF 中的平滑参数 k，业界推荐 60 */
    private static final double K = 60.0;

    private final KnowledgeSearchPort semanticSearch;
    private final KeywordSearchPort keywordSearch;
    private final ExecutorService executor = new ThreadPoolExecutor(2, 4, 60, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(64), task -> {
                Thread thread = new Thread(task, "rag-recall");
                thread.setDaemon(true);
                return thread;
            }, (task, pool) -> {
                if (pool.isShutdown()) throw new RejectedExecutionException("检索器已关闭");
                task.run();
            });

    public HybridRetriever(KnowledgeSearchPort semanticSearch, KeywordSearchPort keywordSearch) {
        this.semanticSearch = semanticSearch;
        this.keywordSearch = keywordSearch;
    }

    @Override
    public void close() { executor.shutdown(); }

    public List<KnowledgeChunk> retrieve(
            String query,
            Long userId,
            Collection<String> scopeTags,
            int candidateK,
            double minScore,
            int fusionK
    ) {
        return retrieveAndFuse(query, candidateK, fusionK, minScore, userId, scopeTags, null);
    }

    public List<KnowledgeChunk> retrieve(
            String query,
            Long userId,
            Collection<String> scopeTags,
            int candidateK,
            double minScore,
            int fusionK,
            Long documentId
    ) {
        return retrieveAndFuse(query, candidateK, fusionK, minScore, userId, scopeTags, documentId);
    }

    public List<KnowledgeChunk> hybridSearch(
            String query,
            int topK,
            double minScore,
            Long userId,
            Collection<String> scopeTags
    ) {
        return retrieveAndFuse(query, topK, topK, minScore, userId, scopeTags, null);
    }

    private List<KnowledgeChunk> retrieveAndFuse(
            String query,
            int candidateK,
            int fusionK,
            double minScore,
            Long userId,
            Collection<String> scopeTags,
            Long documentId
    ) {
        if (query == null || query.isBlank() || candidateK <= 0 || fusionK <= 0) {
            return List.of();
        }

        long startTime = System.currentTimeMillis();

        CompletableFuture<List<KnowledgeChunk>> semantic = CompletableFuture.supplyAsync(
                () -> searchSemantic(query, candidateK, minScore, userId, scopeTags, documentId), executor);
        CompletableFuture<List<KnowledgeChunk>> keyword = CompletableFuture.supplyAsync(
                () -> searchKeyword(query, candidateK, userId, scopeTags, documentId), executor);
        List<KnowledgeChunk> semanticResults = semantic.join();
        log.debug("[HybridRetriever] 语义检索命中 {} 条", semanticResults.size());

        List<KnowledgeChunk> keywordResults = keyword.join();
        log.debug("[HybridRetriever] 关键词检索命中 {} 条", keywordResults.size());

        List<KnowledgeChunk> fused = rrfFusion(semanticResults, keywordResults, fusionK);

        long elapsed = System.currentTimeMillis() - startTime;
        log.info("[HybridRetriever] queryChars={} 语义={} 关键词={} 融合后={} 耗时={}ms",
                query.length(), semanticResults.size(), keywordResults.size(), fused.size(), elapsed);

        return fused;
    }

    private List<KnowledgeChunk> searchSemantic(String query, int topK, double minScore,
                                                Long userId, Collection<String> scopeTags, Long documentId) {
        if (semanticSearch == null) {
            log.warn("[HybridRetriever] 语义检索未装配，降级为仅关键词");
            return List.of();
        }
        try {
            List<KnowledgeChunk> r = documentId == null
                    ? semanticSearch.search(query, topK, minScore, userId, scopeTags)
                    : semanticSearch.search(query, topK, minScore, userId, scopeTags, documentId);
            return r != null ? r : List.of();
        } catch (Exception e) {
            log.warn("[HybridRetriever] 语义检索失败，降级为仅关键词：{}", e.toString());
            return List.of();
        }
    }

    private List<KnowledgeChunk> searchKeyword(String query, int topK,
                                               Long userId, Collection<String> scopeTags, Long documentId) {
        if (keywordSearch == null) {
            log.debug("[HybridRetriever] 关键词检索未装配，仅用语义结果");
            return List.of();
        }
        try {
            List<KnowledgeChunk> r = documentId == null
                    ? keywordSearch.search(query, topK, userId, scopeTags)
                    : keywordSearch.search(query, topK, userId, scopeTags, documentId);
            return r != null ? r : List.of();
        } catch (Exception e) {
            log.warn("[HybridRetriever] 关键词检索失败，仅用语义结果：{}", e.toString());
            return List.of();
        }
    }

    private List<KnowledgeChunk> rrfFusion(
            List<KnowledgeChunk> semanticResults,
            List<KnowledgeChunk> keywordResults,
            int topK
    ) {
        Map<Long, KnowledgeChunk> chunkMap = new HashMap<>();
        for (KnowledgeChunk chunk : semanticResults) {
            chunkMap.put(chunk.getChunkId(), chunk);
        }
        for (KnowledgeChunk chunk : keywordResults) {
            KnowledgeChunk existing = chunkMap.get(chunk.getChunkId());
            if (existing == null) {
                chunkMap.put(chunk.getChunkId(), chunk);
            } else if (chunk.getKeywordScore() > existing.getKeywordScore()) {
                // 双路同时命中的分块保留关键词得分，供下游多维重排序器综合评估
                existing.setKeywordScore(chunk.getKeywordScore());
            }
        }

        Map<Long, Double> rrfScores = new HashMap<>();

        for (int i = 0; i < semanticResults.size(); i++) {
            Long chunkId = semanticResults.get(i).getChunkId();
            double score = 1.0 / (K + i + 1);
            rrfScores.merge(chunkId, score, Double::sum);
        }

        for (int i = 0; i < keywordResults.size(); i++) {
            Long chunkId = keywordResults.get(i).getChunkId();
            double score = 1.0 / (K + i + 1);
            rrfScores.merge(chunkId, score, Double::sum);
        }

        return rrfScores.entrySet().stream()
                .sorted((a, b) -> {
                    int byScore = Double.compare(b.getValue(), a.getValue());
                    return byScore == 0 ? Long.compare(a.getKey(), b.getKey()) : byScore;
                })
                .limit(topK)
                .map(e -> {
                    KnowledgeChunk chunk = chunkMap.get(e.getKey());
                    if (chunk != null) {
                        chunk.setRrfScore(e.getValue());
                    }
                    return chunk;
                })
                .filter(Objects::nonNull)
                .collect(Collectors.toList());
    }
}
