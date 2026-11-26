package cn.ray.runtime.infrastructure.adapter.port.knowledge;

import cn.ray.application.admin.service.SystemConfigService;
import cn.ray.runtime.infrastructure.adapter.repository.knowledge.Bm25IndexRepository;
import cn.ray.domain.knowledge.adapter.port.KeywordSearchPort;
import cn.ray.domain.knowledge.model.valobj.KnowledgeChunk;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * BM25 检索适配器 - 实现 domain 的 {@link KeywordSearchPort}
 *
 * <p>标准 BM25（Okapi）打分 + <strong>延迟物化（Late Materialization）</strong>：
 * <pre>
 *   IDF(t)   = ln(1 + (N - df + 0.5) / (df + 0.5))
 *   score(d) = Σ_t IDF(t) · tf · (k1 + 1) / (tf + k1 · (1 - b + b · dl / avgdl))
 * </pre>
 *
 * <p>第一阶段仅拉取倒排表中的整型与词频列 {@code (chunk_id, document_id, term, tf, chunk_length)} 在内存聚合打分，
 * 筛出 Top-K {@code chunk_id} 后，第二阶段再按主键 {@code IN} 批量回表物化 {@code content} 与 {@code document_title}，
 * 避免多词项命中同一大文本块时的重复数据传输与内存分配。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BM25SearchAdapter implements KeywordSearchPort {

    /** 词频饱和参数 */
    private static final double K1 = 1.2;
    /** 长度归一化强度：1 = 完全归一，0 = 不归一 */
    private static final double B = 0.75;

    private final Bm25IndexRepository bm25IndexRepository;

    @Autowired(required = false)
    private SystemConfigService systemConfigService;

    @Override
    public List<KnowledgeChunk> search(String query, int topK, Long userId, Collection<String> scopeTags) {
        return search(query, topK, userId, scopeTags, null);
    }

    @Override
    public List<KnowledgeChunk> search(String query, int topK, Long userId, Collection<String> scopeTags, Long documentId) {
        if (query == null || query.isBlank() || userId == null || topK <= 0) {
            return List.of();
        }
        if (systemConfigService != null && !systemConfigService.isToolEnabled("rag_search")) {
            log.info("[BM25] rag_search 已被管理员停用，跳过关键词检索");
            return List.of();
        }
        Set<String> terms = new LinkedHashSet<>(Bm25Tokenizer.tokenize(query));
        if (terms.isEmpty()) {
            return List.of();
        }

        Bm25IndexRepository.CorpusStats stats = bm25IndexRepository.corpusStats(userId);
        long corpusSize = stats == null ? 0 : stats.totalChunks();
        if (corpusSize == 0) {
            return List.of();
        }
        double avgLength = Math.max(1.0, stats.avgChunkLength());
        Map<String, Integer> documentFrequency = bm25IndexRepository.documentFrequency(userId, terms);

        // 第一阶段：仅拉取轻量级倒排项打分，不拉取 chunk.content
        List<Bm25IndexRepository.PostingHit> postings = documentId == null
                ? bm25IndexRepository.searchPostingHits(userId, terms, scopeTags)
                : bm25IndexRepository.searchPostingHits(userId, terms, scopeTags, documentId);
        if (postings == null || postings.isEmpty()) {
            return List.of();
        }

        Map<Long, ScoreAccumulator> byChunk = new LinkedHashMap<>();
        for (Bm25IndexRepository.PostingHit hit : postings) {
            double idf = idf(documentFrequency.get(hit.term()), corpusSize);
            double norm = K1 * (1 - B + B * (hit.chunkLength() / avgLength));
            double termScore = idf * (hit.tf() * (K1 + 1)) / (hit.tf() + norm);
            byChunk.computeIfAbsent(hit.chunkId(), id -> new ScoreAccumulator(id, hit.documentId()))
                    .add(hit.term(), termScore);
        }

        double maxScore = byChunk.values().stream().mapToDouble(a -> a.score).max().orElse(0);
        if (maxScore <= 0) {
            return List.of();
        }

        // 先在内存选出 Top-K chunkId，再延迟物化正文
        List<ScoreAccumulator> topAccumulators = byChunk.values().stream()
                .sorted(Comparator.comparingDouble((ScoreAccumulator a) -> a.score).reversed()
                        .thenComparingLong(a -> a.chunkId))
                .limit(topK)
                .toList();

        List<Long> topChunkIds = topAccumulators.stream().map(a -> a.chunkId).toList();
        Map<Long, Bm25IndexRepository.ChunkPayload> payloads =
                bm25IndexRepository.loadChunkPayloads(topChunkIds);

        List<KnowledgeChunk> result = new ArrayList<>(topAccumulators.size());
        int queryTermCount = terms.size();
        for (ScoreAccumulator acc : topAccumulators) {
            Bm25IndexRepository.ChunkPayload payload = payloads.get(acc.chunkId);
            if (payload == null) {
                continue;
            }
            result.add(KnowledgeChunk.builder()
                    .chunkId(acc.chunkId)
                    .documentId(payload.documentId())
                    .documentTitle(payload.documentTitle())
                    .content(payload.content())
                    .chunkIndex(payload.chunkIndex())
                    .keywordScore(calibrateKeywordScore(acc.score, maxScore, acc.matchedTerms(), queryTermCount))
                    .build());
        }
        log.info("[BM25] queryChars={} terms={} postings={} corpus={} 延迟物化命中 {} chunks",
                query.length(), terms.size(), postings.size(), corpusSize, result.size());
        return result;
    }

    /** Okapi BM25 的 IDF；df 缺失时按 1 处理，避免除零与负值 */
    public static double idf(Integer df, long corpusSize) {
        double d = (df == null || df <= 0) ? 1.0 : df;
        return Math.log(1.0 + (corpusSize - d + 0.5) / (d + 0.5));
    }

    /** 计算单项 BM25 词频贡献，供评测与测试复用 */
    public static double scoreTerm(int tf, int chunkLength, double avgLength, Integer df, long corpusSize) {
        double idf = idf(df, corpusSize);
        double norm = K1 * (1 - B + B * (chunkLength / Math.max(1.0, avgLength)));
        return idf * (tf * (K1 + 1)) / (tf + norm);
    }

    /**
     * 结合相对排名、BM25 饱和曲线与查询词覆盖率校准关键词置信度，
     * 避免仅命中单个低区分度单字的噪声分块因 score/maxScore 被强制拔高为 1.0 劫持下游精排。
     */
    public static double calibrateKeywordScore(double rawScore, double maxScore, int matchedTerms, int queryTermCount) {
        if (rawScore <= 0 || maxScore <= 0) return 0.0;
        double relative = Math.min(1.0, rawScore / maxScore);
        double saturation = rawScore / (rawScore + 3.5);
        double coverage = queryTermCount > 0
                ? Math.min(1.0, (double) Math.max(0, matchedTerms) / queryTermCount)
                : saturation;
        return Math.min(1.0, relative * (0.55 * saturation + 0.45 * coverage));
    }

    private static final class ScoreAccumulator {
        private final Long chunkId;
        private final Long documentId;
        private final Set<String> matchedTermSet = new java.util.HashSet<>();
        private double score;

        private ScoreAccumulator(Long chunkId, Long documentId) {
            this.chunkId = chunkId;
            this.documentId = documentId;
        }

        private void add(String term, double termScore) {
            if (term != null) matchedTermSet.add(term);
            this.score += termScore;
        }

        private int matchedTerms() {
            return matchedTermSet.size();
        }
    }
}
