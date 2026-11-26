package cn.ray.runtime.evaluation;

import cn.ray.application.kb.service.rag.ChunkReranker;
import cn.ray.domain.knowledge.adapter.port.KeywordSearchPort;
import cn.ray.domain.knowledge.adapter.port.KnowledgeSearchPort;
import cn.ray.domain.knowledge.model.valobj.KnowledgeChunk;
import cn.ray.domain.knowledge.service.rag.HybridRetriever;
import cn.ray.runtime.infrastructure.adapter.port.knowledge.BM25SearchAdapter;
import cn.ray.runtime.infrastructure.adapter.port.knowledge.Bm25Tokenizer;
import cn.ray.runtime.infrastructure.adapter.port.knowledge.EmbeddingAdapter;
import cn.ray.runtime.infrastructure.adapter.repository.knowledge.Bm25IndexRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * CMRC 2018 公开中文机器阅读理解子集（42 篇维基百科条目 / 168 细粒度分块 / 150 人工问题）
 * 真实稠密向量（BAAI/bge-m3）+ BM25 + RRF + 多维精排消融评测。
 */
class Cmrc2018AblationEvaluationTest {

    record CorpusChunk(long chunkId, long documentId, int chunkIndex, String title, String text) {}

    record QaCase(String id, String question, long goldDocumentId, List<Long> goldChunkIds, List<String> goldAnswers) {}

    record AblationMetrics(String pipeline, int totalCases,
                           double hitAt1, double hitAt3, double hitAt5,
                           double docHitAt5, double mrrAt5, double ndcgAt5,
                           double avgLatencyMs) {}

    record AblationReport(String datasetVersion, String datasetSource, String codeRevision,
                          String embeddingModel, int vectorDimension,
                          int documentCount, int chunkCount, int questionCount,
                          int candidateK, int topK, String generatedAt,
                          String corpusSha256, String casesSha256,
                          List<AblationMetrics> pipelines) {}

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void frozenCmrc2018SubsetMatchesManifestHashesAndValidatesGoldAnswerSpans() throws Exception {
        Path datasetDir = projectRoot().resolve("eval/rag/cmrc2018");
        var manifest = JSON.readTree(datasetDir.resolve("manifest.json").toFile());
        byte[] corpusBytes = Files.readAllBytes(datasetDir.resolve("corpus.json"));
        byte[] casesBytes = Files.readAllBytes(datasetDir.resolve("cases.json"));

        assertEquals(manifest.path("corpusSha256").asText(), sha256(corpusBytes), "CMRC2018 corpus.json SHA-256 校验失败");
        assertEquals(manifest.path("casesSha256").asText(), sha256(casesBytes), "CMRC2018 cases.json SHA-256 校验失败");

        List<CorpusChunk> corpus = List.of(JSON.readValue(corpusBytes, CorpusChunk[].class));
        List<QaCase> cases = List.of(JSON.readValue(casesBytes, QaCase[].class));
        assertEquals(manifest.path("chunkCount").asInt(), corpus.size());
        assertEquals(manifest.path("questionCount").asInt(), cases.size());
        assertTrue(cases.size() >= 100 && cases.size() <= 200, "公开评测题量应处于 100~200 区间");

        Map<Long, CorpusChunk> chunkById = corpus.stream()
                .collect(Collectors.toMap(CorpusChunk::chunkId, Function.identity()));
        for (QaCase qa : cases) {
            assertFalse(qa.question().isBlank());
            assertFalse(qa.goldChunkIds().isEmpty());
            CorpusChunk gold = chunkById.get(qa.goldChunkIds().get(0));
            assertNotNull(gold, "缺失标注分块: " + qa.id());
            assertEquals(qa.goldDocumentId(), gold.documentId());
            assertTrue(qa.goldAnswers().stream().anyMatch(ans -> gold.text().contains(ans)),
                    "标注分块未包含官方答案片段: " + qa.id());
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "rag.eval.cmrc", matches = "true")
    void evaluateCmrc2018AblationWithRealEmbeddings() throws Exception {
        Path root = projectRoot();
        Path datasetDir = root.resolve("eval/rag/cmrc2018");
        var manifest = JSON.readTree(datasetDir.resolve("manifest.json").toFile());
        List<CorpusChunk> corpus = List.of(JSON.readValue(datasetDir.resolve("corpus.json").toFile(), CorpusChunk[].class));
        List<QaCase> cases = List.of(JSON.readValue(datasetDir.resolve("cases.json").toFile(), QaCase[].class));

        boolean requireLive = Boolean.getBoolean("rag.eval.cmrc.live");
        EmbeddingAdapter embeddingAdapter = createConfiguredEmbeddingAdapter(root);
        EmbeddingAdapter.ProbeResult probe = embeddingAdapter.probeRemoteConnectivity();
        String embeddingLabel;
        int vectorDim;
        if (probe.remoteOk()) {
            vectorDim = probe.dimensions();
            assertTrue(vectorDim >= 256, "向量维度异常: " + vectorDim);
            embeddingLabel = String.valueOf(ReflectionTestUtils.getField(embeddingAdapter, "model")) + " (remote-live)";
        } else {
            if (requireLive) {
                fail("真实向量服务连通性探活失败（请配置有效 SILICONFLOW_API_KEY / embedding.api.key 后重试 -Live）: " + probe.message());
            }
            ReflectionTestUtils.setField(embeddingAdapter, "localFallbackEnabled", true);
            float[] sample = embeddingAdapter.embed("CMRC2018 离线连通性校验");
            vectorDim = sample.length;
            embeddingLabel = "local-char-ngram-hash-1024d (offline-smoke; configure SILICONFLOW_API_KEY for live bge-m3)";
        }

        Path evalOutDir = root.resolve("ray-agent-runtime/target/evaluation");
        Files.createDirectories(evalOutDir);
        Path cacheFile = evalOutDir.resolve("cmrc2018-embeddings-cache.json");
        Map<String, float[]> vectorCache = loadVectorCache(cacheFile);

        // 与生产 DocumentIngestService.enrichWithBreadcrumb 对齐：注入条目标题前缀以保留实体归属上下文
        List<String> chunkEmbedTexts = corpus.stream()
                .map(c -> "【" + c.title() + "】\n" + c.text())
                .toList();
        List<String> queryTexts = cases.stream().map(QaCase::question).toList();

        List<String> allToEmbed = new ArrayList<>();
        allToEmbed.addAll(chunkEmbedTexts);
        allToEmbed.addAll(queryTexts);
        ensureCachedVectors(embeddingAdapter, embeddingLabel, allToEmbed, vectorCache, cacheFile, probe.remoteOk());

        Map<Long, float[]> chunkVectors = new HashMap<>(corpus.size() * 2);
        for (int i = 0; i < corpus.size(); i++) {
            chunkVectors.put(corpus.get(i).chunkId(), vectorCache.get(cacheKey(embeddingLabel, chunkEmbedTexts.get(i))));
        }

        int candidateK = manifest.path("candidateK").asInt(12);
        int topK = manifest.path("topK").asInt(5);
        double minScore = probe.remoteOk() ? 0.30 : 0.05;

        KnowledgeSearchPort densePort = new KnowledgeSearchPort() {
            @Override
            public List<KnowledgeChunk> search(String query, int limit, double threshold,
                                               Long userId, Collection<String> scopeTags) {
                float[] qVec = vectorCache.get(cacheKey(embeddingLabel, query));
                if (qVec == null) qVec = embeddingAdapter.embed(query);
                float[] finalQ = qVec;
                return corpus.stream()
                        .map(c -> {
                            double sim = cosine(finalQ, chunkVectors.get(c.chunkId()));
                            return KnowledgeChunk.builder()
                                    .chunkId(c.chunkId())
                                    .documentId(c.documentId())
                                    .documentTitle(c.title())
                                    .content("【" + c.title() + "】\n" + c.text())
                                    .chunkIndex(c.chunkIndex())
                                    .chunkType("paragraph")
                                    .similarity(sim)
                                    .build();
                        })
                        .filter(c -> c.getSimilarity() >= threshold)
                        .sorted(Comparator.comparingDouble(KnowledgeChunk::getSimilarity).reversed()
                                .thenComparingLong(KnowledgeChunk::getChunkId))
                        .limit(limit)
                        .toList();
            }
        };

        CmrcBm25Index inMemoryBm25 = new CmrcBm25Index(corpus);
        BM25SearchAdapter calibratedBm25 = new BM25SearchAdapter(inMemoryBm25);
        KeywordSearchPort legacyUncalibratedBm25 = (query, limit, userId, scopeTags) ->
                legacyUnnormalizedMaxOneBm25(inMemoryBm25, query, limit);
        ChunkReranker upgradedReranker = new ChunkReranker(null);

        List<AblationMetrics> metricsList = new ArrayList<>();
        try (HybridRetriever hybridCalibrated = new HybridRetriever(densePort, calibratedBm25);
             HybridRetriever hybridLegacy = new HybridRetriever(densePort, legacyUncalibratedBm25)) {

            // 1. 单路关键词检索（BM25 Only）
            metricsList.add(runPipeline("1. BM25-Only (单路关键词)", cases,
                    qa -> calibratedBm25.search(qa.question(), topK, 1L, null)));

            // 2. 单路向量检索（Dense Vector Only）
            metricsList.add(runPipeline("2. Dense-Vector-Only (单路向量)", cases,
                    qa -> densePort.search(qa.question(), topK, minScore, 1L, null)));

            // 3. 双路混合检索 RRF（无多维精排）
            metricsList.add(runPipeline("3. Hybrid-RRF (Vector + BM25, k=60)", cases,
                    qa -> hybridCalibrated.retrieve(qa.question(), 1L, null, candidateK, minScore, topK)));

            // 4. 修复前旧版混合 + 旧精排（BM25 max=1.0 强制归一 + Math.max 失真基线）
            metricsList.add(runPipeline("4. Hybrid + Legacy-Reranker (修复前 BM25=1.0 失真)", cases,
                    qa -> legacyRerank(hybridLegacy.retrieve(qa.question(), 1L, null, candidateK, minScore, candidateK), topK)));

            // 5. P0-2 升级后混合检索 + 校准精排（Calibrated BM25 + RRF + CJK Bigram Reranker）
            metricsList.add(runPipeline("5. Hybrid + Calibrated-Reranker (P0-2 最终方案)", cases,
                    qa -> upgradedReranker.rerank(
                            hybridCalibrated.retrieve(qa.question(), 1L, null, candidateK, minScore, candidateK),
                            qa.question(), topK)));
        }

        AblationReport report = new AblationReport(
                manifest.path("version").asText(),
                manifest.path("datasetSource").asText(),
                System.getProperty("rag.eval.revision", "HEAD"),
                embeddingLabel,
                vectorDim,
                manifest.path("documentCount").asInt(),
                corpus.size(),
                cases.size(),
                candidateK,
                topK,
                Instant.now().toString(),
                manifest.path("corpusSha256").asText(),
                manifest.path("casesSha256").asText(),
                metricsList);

        JSON.writerWithDefaultPrettyPrinter().writeValue(evalOutDir.resolve("cmrc2018-ablation.json").toFile(), report);
        String md = renderMarkdownReport(report);
        Files.writeString(evalOutDir.resolve("cmrc2018-ablation.md"), md, StandardCharsets.UTF_8);
        System.out.println("\n" + md);

        AblationMetrics bm25Only = metricsList.get(0);
        AblationMetrics vecOnly = metricsList.get(1);
        AblationMetrics legacyRerank = metricsList.get(3);
        AblationMetrics finalP02 = metricsList.get(4);

        assertTrue(finalP02.mrrAt5() >= bm25Only.mrrAt5(), "混合+校准精排 MRR@5 应不低于单路 BM25");
        assertTrue(finalP02.mrrAt5() > vecOnly.mrrAt5(), "混合+校准精排 MRR@5 应高于单路向量检索");
        assertTrue(finalP02.hitAt1() > legacyRerank.hitAt1(), "P0-2 校准精排 Hit@1 应显著优于修复前 BM25=1.0 失真精排");
    }

    private static AblationMetrics runPipeline(String name, List<QaCase> cases,
                                               Function<QaCase, List<KnowledgeChunk>> pipeline) {
        int hits1 = 0, hits3 = 0, hits5 = 0, docHits5 = 0;
        double mrrSum = 0.0, ndcgSum = 0.0;
        long startNs = System.nanoTime();

        for (QaCase qa : cases) {
            List<KnowledgeChunk> ranked = pipeline.apply(qa);
            Set<Long> goldSet = new LinkedHashSet<>(qa.goldChunkIds());
            int firstGoldRank = -1;
            boolean docHit = false;
            for (int i = 0; i < Math.min(5, ranked.size()); i++) {
                KnowledgeChunk candidate = ranked.get(i);
                if (candidate.getDocumentId() != null && candidate.getDocumentId() == qa.goldDocumentId()) {
                    docHit = true;
                }
                if (firstGoldRank < 0 && goldSet.contains(candidate.getChunkId())) {
                    firstGoldRank = i + 1;
                }
            }
            if (docHit) docHits5++;
            if (firstGoldRank == 1) hits1++;
            if (firstGoldRank > 0 && firstGoldRank <= 3) hits3++;
            if (firstGoldRank > 0 && firstGoldRank <= 5) {
                hits5++;
                mrrSum += 1.0 / firstGoldRank;
                ndcgSum += 1.0 / (Math.log(firstGoldRank + 1) / Math.log(2.0));
            }
        }
        double avgMs = ((System.nanoTime() - startNs) / 1_000_000.0) / Math.max(1, cases.size());
        int n = cases.size();
        return new AblationMetrics(name, n,
                round4((double) hits1 / n),
                round4((double) hits3 / n),
                round4((double) hits5 / n),
                round4((double) docHits5 / n),
                round4(mrrSum / n),
                round4(ndcgSum / n),
                round4(avgMs));
    }

    /** 复现修复前旧版 BM25SearchAdapter(score/maxScore 恒为 1.0) 行为，用于真实数据 A/B 对照 */
    private static List<KnowledgeChunk> legacyUnnormalizedMaxOneBm25(CmrcBm25Index index, String query, int topK) {
        Set<String> terms = new LinkedHashSet<>(Bm25Tokenizer.tokenize(query));
        if (terms.isEmpty()) return List.of();
        Bm25IndexRepository.CorpusStats stats = index.corpusStats(1L);
        Map<String, Integer> df = index.documentFrequency(1L, terms);
        List<Bm25IndexRepository.PostingHit> hits = index.searchPostingHits(1L, terms, null);
        Map<Long, Double> scores = new LinkedHashMap<>();
        for (Bm25IndexRepository.PostingHit hit : hits) {
            scores.merge(hit.chunkId(), BM25SearchAdapter.scoreTerm(
                    hit.tf(), hit.chunkLength(), stats.avgChunkLength(), df.get(hit.term()), stats.totalChunks()), Double::sum);
        }
        double max = scores.values().stream().mapToDouble(Double::doubleValue).max().orElse(0.0);
        if (max <= 0) return List.of();
        List<Map.Entry<Long, Double>> top = scores.entrySet().stream()
                .sorted(Map.Entry.<Long, Double>comparingByValue().reversed().thenComparingLong(Map.Entry::getKey))
                .limit(topK)
                .toList();
        Map<Long, Bm25IndexRepository.ChunkPayload> payloads = index.loadChunkPayloads(top.stream().map(Map.Entry::getKey).toList());
        return top.stream().map(e -> {
            var p = payloads.get(e.getKey());
            return KnowledgeChunk.builder()
                    .chunkId(e.getKey())
                    .documentId(p.documentId())
                    .documentTitle(p.documentTitle())
                    .content(p.content())
                    .chunkIndex(p.chunkIndex())
                    .keywordScore(e.getValue() / max)
                    .build();
        }).toList();
    }

    /** 复现修复前旧版 ChunkReranker(Math.max(sim, kw) * 0.85) 公式，用于真实数据 A/B 对照 */
    private static List<KnowledgeChunk> legacyRerank(List<KnowledgeChunk> chunks, int topK) {
        return chunks.stream()
                .sorted(Comparator.comparingDouble((KnowledgeChunk c) -> {
                    double best = Math.max(c.getSimilarity(), c.getKeywordScore());
                    double second = Math.min(c.getSimilarity(), c.getKeywordScore());
                    double simScore = Math.min(1.0, best * 0.85 + second * 0.15);
                    double pos = c.getChunkIndex() != null && c.getChunkIndex() < 7 ? 1.0 : 0.8;
                    int len = c.getContent() == null ? 0 : c.getContent().length();
                    double lenScore = (len >= 300 && len <= 700) ? 1.0 : ((len >= 100 && len < 300) ? 0.8 : 0.5);
                    return 0.70 * simScore + 0.10 * 0.5 + 0.10 * pos + 0.05 * lenScore;
                }).reversed())
                .limit(topK)
                .toList();
    }

    private static EmbeddingAdapter createConfiguredEmbeddingAdapter(Path root) throws Exception {
        StandardEnvironment env = new StandardEnvironment();
        MutablePropertySources sources = env.getPropertySources();
        YamlPropertySourceLoader loader = new YamlPropertySourceLoader();

        Path localYml = root.resolve("ray-agent-runtime/src/main/resources/application-local.yml");
        if (Files.exists(localYml)) {
            for (PropertySource<?> ps : loader.load("local", new FileSystemResource(localYml))) {
                sources.addLast(ps);
            }
        }
        Path mainYml = root.resolve("ray-agent-runtime/src/main/resources/application.yml");
        if (Files.exists(mainYml)) {
            for (PropertySource<?> ps : loader.load("main", new FileSystemResource(mainYml))) {
                sources.addLast(ps);
            }
        }

        EmbeddingAdapter adapter = new EmbeddingAdapter();
        String url = firstNonBlank(System.getenv("RAY_EVAL_EMBEDDING_URL"),
                env.getProperty("embedding.api.url"), env.getProperty("embedding.api-url"),
                "https://api.siliconflow.cn/v1/embeddings");
        String key = firstNonBlank(System.getenv("RAY_EVAL_EMBEDDING_KEY"), System.getenv("SILICONFLOW_API_KEY"),
                env.getProperty("embedding.api.key"), env.getProperty("embedding.api-key"), "");
        String model = firstNonBlank(System.getenv("RAY_EVAL_EMBEDDING_MODEL"),
                env.getProperty("embedding.model"), "BAAI/bge-m3");
        ReflectionTestUtils.setField(adapter, "apiUrl", url);
        ReflectionTestUtils.setField(adapter, "apiKey", key);
        ReflectionTestUtils.setField(adapter, "model", model);
        ReflectionTestUtils.setField(adapter, "localFallbackEnabled", false);
        return adapter;
    }

    private static String firstNonBlank(String... candidates) {
        for (String c : candidates) {
            if (c != null && !c.isBlank()) return c.trim();
        }
        return "";
    }

    private static void ensureCachedVectors(EmbeddingAdapter adapter, String modelLabel, List<String> texts,
                                            Map<String, float[]> cache, Path cacheFile, boolean persistCache) throws Exception {
        List<String> missing = texts.stream()
                .distinct()
                .filter(t -> !cache.containsKey(cacheKey(modelLabel, t)))
                .toList();
        if (missing.isEmpty()) return;
        System.out.printf("[CMRC2018 Eval] Computing embeddings (%s) for %d texts...%n", modelLabel, missing.size());
        List<float[]> embedded = adapter.embedBatch(missing);
        for (int i = 0; i < missing.size(); i++) {
            cache.put(cacheKey(modelLabel, missing.get(i)), embedded.get(i));
        }
        if (persistCache) {
            JSON.writeValue(cacheFile.toFile(), cache);
        }
    }

    private static Map<String, float[]> loadVectorCache(Path cacheFile) {
        if (!Files.exists(cacheFile)) return new LinkedHashMap<>();
        try {
            return JSON.readValue(cacheFile.toFile(), new TypeReference<>() {});
        } catch (Exception ignored) {
            return new LinkedHashMap<>();
        }
    }

    private static String cacheKey(String model, String text) {
        return model + ":" + sha256(text.getBytes(StandardCharsets.UTF_8));
    }

    private static double cosine(float[] a, float[] b) {
        if (a == null || b == null || a.length != b.length) return 0.0;
        double dot = 0.0, na = 0.0, nb = 0.0;
        for (int i = 0; i < a.length; i++) {
            dot += (double) a[i] * b[i];
            na += (double) a[i] * a[i];
            nb += (double) b[i] * b[i];
        }
        return (na <= 0 || nb <= 0) ? 0.0 : dot / (Math.sqrt(na) * Math.sqrt(nb));
    }

    private static String renderMarkdownReport(AblationReport r) {
        StringBuilder sb = new StringBuilder();
        sb.append("# CMRC 2018 中文公开问答子集 — 混合检索与精排消融实验报告\n\n");
        sb.append("- **数据集版本**：`").append(r.datasetVersion()).append("`（").append(r.datasetSource()).append("）\n");
        sb.append("- **语料规模**：").append(r.documentCount()).append(" 篇维基百科长文 → **")
                .append(r.chunkCount()).append(" 个句子对齐细粒度分块**（同篇多段构成天然困难负样本）\n");
        sb.append("- **评测题量**：**").append(r.questionCount()).append(" 道人工标注自然语言问题**（精确答案跨度对齐）\n");
        boolean isRemoteLive = r.embeddingModel() != null && r.embeddingModel().contains("(remote-live)");
        sb.append("- **向量表示模式**：`").append(r.embeddingModel()).append("`（")
                .append(r.vectorDimension()).append(" 维")
                .append(isRemoteLive ? "，真实远端向量直连・关闭本地哈希降级" : "，离线烟雾模式・配置有效 SILICONFLOW_API_KEY 后执行 -Live 生成真实 bge-m3 指标")
                .append("）\n");
        sb.append("- **召回参数**：`candidateK = ").append(r.candidateK()).append("`, `topK = ").append(r.topK()).append("`\n");
        sb.append("- **代码提交**：`").append(r.codeRevision()).append("`\n\n");
        sb.append("## 消融结果对比\n\n");
        sb.append("| 检索与重排管线 | Hit@1 | Hit@3 | Hit@5 | DocHit@5 | MRR@5 | NDCG@5 | 单题均耗(ms) |\n");
        sb.append("| :--- | :---: | :---: | :---: | :---: | :---: | :---: | :---: |\n");
        for (AblationMetrics m : r.pipelines()) {
            sb.append(String.format("| %s | %.2f%% | %.2f%% | %.2f%% | %.2f%% | %.4f | %.4f | %.2f |\n",
                    m.pipeline(), m.hitAt1() * 100, m.hitAt3() * 100, m.hitAt5() * 100,
                    m.docHitAt5() * 100, m.mrrAt5(), m.ndcgAt5(), m.avgLatencyMs()));
        }
        return sb.toString();
    }

    private static double round4(double v) {
        return Math.round(v * 10_000.0) / 10_000.0;
    }

    private static Path projectRoot() {
        Path current = Path.of("").toAbsolutePath();
        while (current != null && !Files.exists(current.resolve("eval/rag/manifest.json"))) {
            current = current.getParent();
        }
        assertNotNull(current, "未找到项目根目录");
        return current;
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 适配生产 BM25IndexRepository 的内存倒排表（索引内容与稠密向量侧保持一致：含标题前缀）。 */
    private static final class CmrcBm25Index extends Bm25IndexRepository {
        private record Entry(CorpusChunk chunk, String fullContent, Map<String, Integer> tf, int length) {}
        private final List<Entry> entries;

        CmrcBm25Index(List<CorpusChunk> corpus) {
            super(null);
            this.entries = corpus.stream().map(c -> {
                String full = "【" + c.title() + "】\n" + c.text();
                Map<String, Integer> freq = Bm25Tokenizer.termFrequency(full);
                int len = freq.values().stream().mapToInt(Integer::intValue).sum();
                return new Entry(c, full, freq, Math.max(1, len));
            }).toList();
        }

        @Override public long countChunks(Long userId) { return entries.size(); }
        @Override public double averageChunkLength(Long userId) {
            return entries.stream().mapToInt(Entry::length).average().orElse(1.0);
        }
        @Override public CorpusStats corpusStats(Long userId) {
            return new CorpusStats(countChunks(userId), averageChunkLength(userId));
        }
        @Override public Map<String, Integer> documentFrequency(Long userId, Collection<String> terms) {
            return terms.stream().distinct().collect(Collectors.toMap(t -> t,
                    t -> (int) entries.stream().filter(e -> e.tf().containsKey(t)).count()));
        }
        @Override public List<PostingHit> searchPostingHits(Long userId, Collection<String> terms, Collection<String> scopeTags) {
            List<PostingHit> hits = new ArrayList<>();
            for (Entry e : entries) {
                for (String t : terms) {
                    Integer count = e.tf().get(t);
                    if (count != null && count > 0) {
                        hits.add(new PostingHit(e.chunk().chunkId(), e.chunk().documentId(), t, count, e.length()));
                    }
                }
            }
            return hits;
        }
        @Override public Map<Long, ChunkPayload> loadChunkPayloads(Collection<Long> chunkIds) {
            Set<Long> set = new LinkedHashSet<>(chunkIds);
            return entries.stream()
                    .filter(e -> set.contains(e.chunk().chunkId()))
                    .collect(Collectors.toMap(e -> e.chunk().chunkId(), e -> new ChunkPayload(
                            e.chunk().chunkId(), e.chunk().documentId(), e.chunk().title(),
                            e.fullContent(), e.chunk().chunkIndex())));
        }
    }
}
