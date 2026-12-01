package cn.ray.agent.service.kb.eval;

import cn.ray.agent.mapper.Bm25IndexMapper;
import cn.ray.agent.model.RagChunk;
import cn.ray.agent.service.kb.rag.Bm25Searcher;
import cn.ray.agent.service.kb.rag.Bm25Tokenizer;
import cn.ray.agent.service.kb.rag.ChunkReranker;
import cn.ray.agent.service.kb.rag.HybridRetriever;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * RAG 离线检索与四路消融评测引擎（对应链路 4：用客观指标证明为什么要用“双路召回 + RRF + Rerank”）。
 *
 * 三大核心检索评价指标定义（面试高频考点）：
 * 1. Hit@K（命中率）：前 K 条召回结果里只要包含至少 1 条标准答案分块，记 1 分，否则 0 分。衡量“能不能捞回来”。
 * 2. MRR@K（Mean Reciprocal Rank，平均倒数排名）：第 1 个命中的标准分块排在第 rank 名（从 1 开始），得分为 1/rank（如第 1 名得 1.0，第 2 名得 0.5，未进前 K 得 0）。衡量“正确资料排得够不够靠前”。
 * 3. NDCG@K（归一化折损累计增益）：考虑多条标准分块的综合位置质量，DCG = Σ (1 / log2(rank + 1))，再除以理想最优排列 IDCG 归一化到 [0, 1]。
 */
public class RagEvaluator {

    public record CorpusChunk(long chunkId, long documentId, int chunkIndex, String title, String text) {}

    public record EvalCase(String id, String question, long goldDocumentId,
                           List<Long> goldChunkIds, List<String> goldAnswers) {}

    public record CaseScore(double hitAt1, double hitAt3, double hitAt5,
                            double mrrAt5, double ndcgAt5) {}

    public record PipelineSummary(String pipelineName, int totalCases,
                                  double hitAt1, double hitAt3, double hitAt5,
                                  double mrrAt5, double ndcgAt5, double avgLatencyMs) {}

    private static final double LOG2 = Math.log(2.0);

    /**
     * 计算单道评测题的五大检索指标（Hit@1 / Hit@3 / Hit@5 / MRR@5 / NDCG@5）。
     */
    public static CaseScore computeCaseScore(List<Long> rankedChunkIds, List<Long> goldChunkIds) {
        if (goldChunkIds == null || goldChunkIds.isEmpty() || rankedChunkIds == null || rankedChunkIds.isEmpty()) {
            return new CaseScore(0, 0, 0, 0, 0);
        }
        Set<Long> goldSet = new HashSet<>(goldChunkIds);
        int limit5 = Math.min(5, rankedChunkIds.size());

        boolean hit1 = rankedChunkIds.size() >= 1 && goldSet.contains(rankedChunkIds.get(0));
        boolean hit3 = false;
        boolean hit5 = false;
        double mrr5 = 0.0;
        double dcg5 = 0.0;

        for (int i = 0; i < limit5; i++) {
            if (goldSet.contains(rankedChunkIds.get(i))) {
                int rank = i + 1;
                if (rank <= 3) {
                    hit3 = true;
                }
                hit5 = true;
                if (mrr5 == 0.0) {
                    mrr5 = 1.0 / rank;
                }
                // 二元相关性 gain=1 时，位置折损增量为 1 / log2(rank + 1)
                dcg5 += 1.0 / (Math.log(rank + 1.0) / LOG2);
            }
        }

        // 理想最优排列 IDCG@5：假设所有标准答案分块都排在最前面第 1..M 名
        int idealHits = Math.min(5, goldSet.size());
        double idcg5 = 0.0;
        for (int r = 1; r <= idealHits; r++) {
            idcg5 += 1.0 / (Math.log(r + 1.0) / LOG2);
        }
        double ndcg5 = idcg5 > 0 ? (dcg5 / idcg5) : 0.0;

        return new CaseScore(hit1 ? 1.0 : 0.0, hit3 ? 1.0 : 0.0, hit5 ? 1.0 : 0.0, mrr5, ndcg5);
    }

    /**
     * 余弦相似度计算：用于离线语料库稠密向量检索对比。
     */
    public static double cosineSimilarity(float[] a, float[] b) {
        if (a == null || b == null || a.length != b.length || a.length == 0) {
            return 0.0;
        }
        double dot = 0.0;
        double normA = 0.0;
        double normB = 0.0;
        for (int i = 0; i < a.length; i++) {
            dot += (double) a[i] * b[i];
            normA += (double) a[i] * a[i];
            normB += (double) b[i] * b[i];
        }
        double denom = Math.sqrt(normA) * Math.sqrt(normB);
        return denom > 1e-9 ? (dot / denom) : 0.0;
    }

    /**
     * 在同一批冻结语料与问题集上一次性跑完四组消融实验：
     *   1. Dense-Only（仅向量检索）
     *   2. BM25-Only（仅关键词检索）
     *   3. Hybrid-RRF（双路并行 + RRF 排名融合）
     *   4. Hybrid-RRF+Rerank（双路 RRF + Bigram 多维精排）
     */
    public List<PipelineSummary> runFourWayAblation(List<CorpusChunk> corpus,
                                                    List<EvalCase> cases,
                                                    Function<String, float[]> embedFn,
                                                    int candidateK,
                                                    int topK) {
        // 预先构建语料向量索引与内存 BM25 倒排表（复刻线上完全一致的算分逻辑）
        Map<Long, CorpusChunk> chunkMap = new HashMap<>(corpus.size());
        Map<Long, float[]> corpusVectors = new HashMap<>(corpus.size());
        Map<String, List<Bm25IndexMapper.PostingHit>> invertedIndex = new HashMap<>();
        Map<String, Integer> dfMap = new HashMap<>();
        long totalTerms = 0;

        for (CorpusChunk c : corpus) {
            chunkMap.put(c.chunkId(), c);
            corpusVectors.put(c.chunkId(), embedFn.apply("【章节：" + c.title() + "】\n" + c.text()));
            Map<String, Integer> tfMap = Bm25Tokenizer.termFrequencies(c.text());
            int chunkLen = tfMap.values().stream().mapToInt(Integer::intValue).sum();
            totalTerms += chunkLen;
            for (Map.Entry<String, Integer> e : tfMap.entrySet()) {
                dfMap.merge(e.getKey(), 1, Integer::sum);
                invertedIndex.computeIfAbsent(e.getKey(), k -> new ArrayList<>())
                        .add(new Bm25IndexMapper.PostingHit(c.chunkId(), c.documentId(), e.getKey(), e.getValue(), chunkLen));
            }
        }
        double avgChunkLen = corpus.isEmpty() ? 1.0 : Math.max(1.0, (double) totalTerms / corpus.size());

        HybridRetriever.RecallFunction denseFn = (query, k, minScore, uid, scopes) -> {
            float[] qVec = embedFn.apply(query);
            return corpus.stream()
                    .map(c -> RagChunk.builder()
                            .chunkId(c.chunkId())
                            .documentId(c.documentId())
                            .documentTitle(c.title())
                            .content(c.text())
                            .chunkIndex(c.chunkIndex())
                            .similarity(cosineSimilarity(qVec, corpusVectors.get(c.chunkId())))
                            .build())
                    .filter(rc -> rc.getSimilarity() >= minScore)
                    .sorted(Comparator.comparingDouble(RagChunk::getSimilarity).reversed())
                    .limit(k)
                    .toList();
        };

        HybridRetriever.RecallFunction bm25Fn = (query, k, minScore, uid, scopes) -> {
            Set<String> qTerms = new LinkedHashSet<>(Bm25Tokenizer.tokenize(query));
            List<Bm25IndexMapper.PostingHit> hits = new ArrayList<>();
            for (String t : qTerms) {
                List<Bm25IndexMapper.PostingHit> list = invertedIndex.get(t);
                if (list != null) {
                    hits.addAll(list);
                }
            }
            return Bm25Searcher.scoreAndSelectTopK(hits, dfMap, corpus.size(), avgChunkLen, qTerms.size(), k)
                    .stream()
                    .map(sc -> {
                        CorpusChunk raw = chunkMap.get(sc.chunkId());
                        return RagChunk.builder()
                                .chunkId(sc.chunkId())
                                .documentId(sc.documentId())
                                .documentTitle(raw.title())
                                .content(raw.text())
                                .chunkIndex(raw.chunkIndex())
                                .keywordScore(sc.calibratedScore())
                                .build();
                    }).toList();
        };

        HybridRetriever hybridRetriever = new HybridRetriever(denseFn, bm25Fn, Runnable::run);
        ChunkReranker reranker = new ChunkReranker(null);

        return List.of(
                evaluateSinglePipeline("1. Dense-Only (纯向量)", cases,
                        q -> denseFn.recall(q, topK, 0.0, 1L, List.of())),
                evaluateSinglePipeline("2. BM25-Only (纯关键词)", cases,
                        q -> bm25Fn.recall(q, topK, 0.0, 1L, List.of())),
                evaluateSinglePipeline("3. Hybrid-RRF (双路融合)", cases,
                        q -> hybridRetriever.retrieve(q, 1L, List.of(), candidateK, 0.0, topK)),
                evaluateSinglePipeline("4. Hybrid-RRF + Rerank (最终完整管线)", cases,
                        q -> reranker.rerank(hybridRetriever.retrieve(q, 1L, List.of(), candidateK, 0.0, candidateK), q, topK))
        );
    }

    private PipelineSummary evaluateSinglePipeline(String name,
                                                   List<EvalCase> cases,
                                                   Function<String, List<RagChunk>> runner) {
        double sumHit1 = 0, sumHit3 = 0, sumHit5 = 0, sumMrr5 = 0, sumNdcg5 = 0;
        long startNs = System.nanoTime();

        for (EvalCase c : cases) {
            List<Long> rankedIds = runner.apply(c.question()).stream()
                    .map(RagChunk::getChunkId)
                    .toList();
            CaseScore score = computeCaseScore(rankedIds, c.goldChunkIds());
            sumHit1 += score.hitAt1();
            sumHit3 += score.hitAt3();
            sumHit5 += score.hitAt5();
            sumMrr5 += score.mrrAt5();
            sumNdcg5 += score.ndcgAt5();
        }

        double elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0;
        int n = Math.max(1, cases.size());
        return new PipelineSummary(
                name,
                cases.size(),
                round4(sumHit1 / n),
                round4(sumHit3 / n),
                round4(sumHit5 / n),
                round4(sumMrr5 / n),
                round4(sumNdcg5 / n),
                round4(elapsedMs / n)
        );
    }

    private static double round4(double val) {
        return Math.round(val * 10000.0) / 10000.0;
    }
}
