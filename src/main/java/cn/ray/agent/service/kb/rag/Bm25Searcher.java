package cn.ray.agent.service.kb.rag;

import cn.ray.agent.entity.Bm25TermEntity;
import cn.ray.agent.entity.DocumentChunkEntity;
import cn.ray.agent.mapper.Bm25IndexMapper;
import cn.ray.agent.model.RagChunk;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Okapi BM25 关键词检索器 + 两阶段延迟物化（Late Materialization）。
 *
 * 为什么要搞“两阶段延迟物化”而不是一条 SQL 直接 JOIN document_chunk 把 content 全查出来？
 * 假设用户问了一句 8 个词的问题，倒排表里命中了 800 个分块、共 3000 条倒排行；
 * 如果第 1 步就直接 JOIN 拉出每块 500 字的 content，一次查询要在数据库和 JVM 之间重复传输上百万字符！
 * 两阶段做法：
 *   第 1 阶段只拉取极小的整数打分列 (chunkId, term, tf, chunkLength)，在内存算完 BM25 选出前 12 名 chunkId；
 *   第 2 阶段只拿这 12 个主键去 document_chunk 回表查一次正文，IO 开销直降 95% 以上。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class Bm25Searcher {

    /** 词频饱和常数：防止同一个词在长段落里重复出现 20 次把总分无限拉高 */
    public static final double K1 = 1.2;
    /** 段落长度惩罚系数：长段落天然更容易撞上关键词，需按 chunkLen / avgLen 做归一化 */
    public static final double B = 0.75;
    private static final int BATCH_INSERT_LIMIT = 500;

    private final Bm25IndexMapper bm25Mapper;

    public record PreparedChunkTerms(int tokenCount, Map<String, Integer> termFrequencies) {}

    /**
     * 事务外预处理单个分块的 BM25 分词与总词数，供入库写 document_chunk.token_count 及后续写倒排表复用。
     */
    public PreparedChunkTerms prepareChunkTerms(String content) {
        Map<String, Integer> tfMap = Bm25Tokenizer.termFrequencies(content);
        int tokenCount = tfMap.values().stream().mapToInt(Integer::intValue).sum();
        return new PreparedChunkTerms(tokenCount, tfMap);
    }

    /**
     * 批量写入指定文档各分块的 BM25 倒排词频表（500 条一批，由 BM25 模块统一维护读写表结构不变量）。
     */
    public void writeDocumentIndex(Long userId,
                                   List<DocumentChunkEntity> savedChunks,
                                   Map<Integer, Map<String, Integer>> precomputedTfByIndex) {
        if (savedChunks == null || savedChunks.isEmpty()) {
            return;
        }
        List<Bm25TermEntity> termRows = new ArrayList<>();
        for (DocumentChunkEntity sc : savedChunks) {
            Map<String, Integer> tfMap = precomputedTfByIndex == null ? null : precomputedTfByIndex.get(sc.getChunkIndex());
            if (tfMap == null) {
                tfMap = Bm25Tokenizer.termFrequencies(sc.getContent());
            }
            for (Map.Entry<String, Integer> entry : tfMap.entrySet()) {
                termRows.add(Bm25TermEntity.builder()
                        .chunkId(sc.getId())
                        .userId(userId)
                        .term(entry.getKey())
                        .tf(entry.getValue())
                        .build());
            }
        }
        for (int i = 0; i < termRows.size(); i += BATCH_INSERT_LIMIT) {
            bm25Mapper.batchInsertTerms(termRows.subList(i, Math.min(i + BATCH_INSERT_LIMIT, termRows.size())));
        }
    }

    /**
     * 删除指定文档关联的全部 BM25 倒排记录（文档覆盖重建或软删时调用）。
     */
    public void deleteDocumentIndex(Long documentId) {
        bm25Mapper.deleteByDocumentId(documentId);
    }

    public List<RagChunk> search(String query, int topK, Long userId, Collection<String> scopeTags) {
        if (query == null || query.isBlank() || userId == null || topK <= 0) {
            return List.of();
        }
        Set<String> queryTerms = new LinkedHashSet<>(Bm25Tokenizer.tokenize(query));
        if (queryTerms.isEmpty()) {
            return List.of();
        }

        Bm25IndexMapper.CorpusStats stats = bm25Mapper.getCorpusStats(userId);
        if (stats == null || stats.totalChunks() <= 0) {
            return List.of();
        }

        Map<String, Integer> dfMap = new HashMap<>();
        for (Bm25IndexMapper.TermDfRow row : bm25Mapper.listDocumentFrequencies(userId, queryTerms)) {
            dfMap.put(row.term(), row.df());
        }

        // 第 1 阶段：仅查轻量级倒排项并在内存完成 BM25 打分排序
        List<Bm25IndexMapper.PostingHit> postings = bm25Mapper.searchPostings(userId, queryTerms, scopeTags);
        if (postings == null || postings.isEmpty()) {
            return List.of();
        }

        List<ScoredChunk> topScored = scoreAndSelectTopK(
                postings, dfMap, stats.totalChunks(), stats.avgChunkLength(), queryTerms.size(), topK);
        if (topScored.isEmpty()) {
            return List.of();
        }

        // 第 2 阶段：仅对胜出的 Top-K chunkId 批量回表物化正文与标题
        List<Long> topIds = topScored.stream().map(ScoredChunk::chunkId).toList();
        Map<Long, Bm25IndexMapper.ChunkPayload> payloadMap = bm25Mapper.loadChunkPayloads(topIds).stream()
                .collect(Collectors.toMap(Bm25IndexMapper.ChunkPayload::chunkId, Function.identity()));

        List<RagChunk> results = new ArrayList<>(topScored.size());
        for (ScoredChunk sc : topScored) {
            Bm25IndexMapper.ChunkPayload payload = payloadMap.get(sc.chunkId());
            if (payload == null) {
                continue;
            }
            results.add(RagChunk.builder()
                    .chunkId(sc.chunkId())
                    .documentId(payload.documentId())
                    .documentTitle(payload.documentTitle())
                    .content(payload.content())
                    .chunkIndex(payload.chunkIndex())
                    .keywordScore(sc.calibratedScore())
                    .build());
        }
        return results;
    }

    /**
     * 纯内存 BM25 核心打分算法（抽成无 DB 依赖方法，方便离线评测集直接复用同一套生产算分逻辑）。
     */
    public static List<ScoredChunk> scoreAndSelectTopK(List<Bm25IndexMapper.PostingHit> postings,
                                                       Map<String, Integer> dfMap,
                                                       long totalChunks,
                                                       double avgChunkLength,
                                                       int queryTermCount,
                                                       int topK) {
        double safeAvgLen = Math.max(1.0, avgChunkLength);
        Map<Long, Accumulator> byChunk = new LinkedHashMap<>();

        for (Bm25IndexMapper.PostingHit hit : postings) {
            double idf = computeIdf(dfMap.getOrDefault(hit.term(), 1), totalChunks);
            double lengthNorm = K1 * (1.0 - B + B * (hit.chunkLength() / safeAvgLen));
            double termScore = idf * (hit.tf() * (K1 + 1.0)) / (hit.tf() + lengthNorm);
            byChunk.computeIfAbsent(hit.chunkId(), id -> new Accumulator(id, hit.documentId()))
                    .add(hit.term(), termScore);
        }

        double maxRaw = byChunk.values().stream().mapToDouble(a -> a.rawScore).max().orElse(0.0);
        if (maxRaw <= 0.0) {
            return List.of();
        }

        return byChunk.values().stream()
                .sorted(Comparator.comparingDouble((Accumulator a) -> a.rawScore).reversed()
                        .thenComparingLong(a -> a.chunkId))
                .limit(topK)
                .map(a -> new ScoredChunk(
                        a.chunkId,
                        a.documentId,
                        a.rawScore,
                        calibrateScore(a.rawScore, maxRaw, a.matchedTerms.size(), queryTermCount)
                ))
                .toList();
    }

    public static double computeIdf(int df, long totalChunks) {
        double safeDf = Math.max(1.0, df);
        return Math.log(1.0 + (totalChunks - safeDf + 0.5) / (safeDf + 0.5));
    }

    /**
     * 校准关键词得分至 [0, 1]：同时考虑批内相对分、绝对分饱和度与查询词覆盖率，
     * 防止只撞上 1 个常见单字的噪声块被 rawScore/maxRaw 硬顶成满分 1.0。
     */
    public static double calibrateScore(double rawScore, double maxRaw, int matchedTerms, int queryTermCount) {
        if (rawScore <= 0 || maxRaw <= 0) {
            return 0.0;
        }
        double relative = Math.min(1.0, rawScore / maxRaw);
        double saturation = rawScore / (rawScore + 3.5);
        double coverage = queryTermCount <= 0 ? 1.0 : Math.min(1.0, (double) matchedTerms / queryTermCount);
        return Math.min(1.0, 0.45 * relative + 0.35 * saturation + 0.20 * coverage);
    }

    public record ScoredChunk(long chunkId, long documentId, double rawScore, double calibratedScore) {}

    private static final class Accumulator {
        final long chunkId;
        final long documentId;
        double rawScore;
        final Set<String> matchedTerms = new HashSet<>();

        Accumulator(long chunkId, long documentId) {
            this.chunkId = chunkId;
            this.documentId = documentId;
        }

        void add(String term, double delta) {
            this.rawScore += delta;
            this.matchedTerms.add(term);
        }
    }
}
