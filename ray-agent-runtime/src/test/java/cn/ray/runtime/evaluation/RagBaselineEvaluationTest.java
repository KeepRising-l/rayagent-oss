package cn.ray.runtime.evaluation;

import cn.ray.application.kb.service.rag.KnowledgeQueryContext;
import cn.ray.application.session.model.MessageEntity;
import cn.ray.domain.agent.model.message.ModelChunk;
import cn.ray.domain.agent.model.valobj.ModelConfig;
import cn.ray.domain.agent.service.execution.ExecutionCancellation;
import cn.ray.domain.knowledge.model.valobj.KnowledgeChunk;
import cn.ray.domain.knowledge.service.answer.KnowledgeAnswerService;
import cn.ray.domain.knowledge.service.answer.KnowledgeStreamCallback;
import cn.ray.domain.knowledge.service.rag.CitationAssembler;
import cn.ray.domain.knowledge.service.rag.HybridRetriever;
import cn.ray.runtime.infrastructure.adapter.port.knowledge.BM25SearchAdapter;
import cn.ray.runtime.infrastructure.adapter.port.llm.MiMoModelAdapter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/** 显式运行的语料基线。断言数据和报告完整性，检索低分保留在报告中供后续改进。 */
@EnabledIfSystemProperty(named = "rag.eval", matches = "true")
class RagBaselineEvaluationTest {
    record Passage(long id, String title, String sourcePath, String sourceRevision, int startLine, int endLine,
                   String sourceSha256, String textSha256, String text) {}
    record Example(String id, String split, String category, String question, List<String> previousQuestions,
                   List<Long> relevantChunkIds, List<String> expectedFacts) {}
    record Hit(long chunkId, String title, double keywordScore, double rrfScore) {}
    record Event(String stage, long elapsedMs, Map<String, Object> details) {}
    record Generation(String status, String answer, Long firstContentMs, long totalMs, ModelChunk.TokenUsage usage,
                      Double factCoverage, Double citationMarkerPrecision, String errorCategory) {}
    record CaseResult(String caseId, String split, String category, String variant, String question, String retrievalQuery,
                      Long anchorMessageId, List<Long> relevantChunkIds, List<Hit> hits, List<Long> evidenceDocumentIds,
                      Boolean hitAt5, Double recallAt5, Double reciprocalRankAt5, long retrievalMs,
                      Generation generation, List<Event> events) {}
    record Summary(String split, String category, String variant, int answerableCases, Double hitRateAt5,
                   Double recallAt5, Double mrrAt5, int unanswerableCases, Double unanswerableCandidateRate) {}
    record Report(String datasetVersion, String sourceRevision, String codeRevision, String harnessSha256, String generatedAt,
                  String corpusSha256, String casesSha256, String retrievalMode, String storageMode,
                  int candidateK, int topK, String model, String generationCoverage,
                  List<Summary> summaries, List<CaseResult> results) {}

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<String> SCOPE = List.of("repo-docs");
    private static final Pattern CITATION_MARKER = Pattern.compile("\\[(\\d+)]");

    @Test void evaluateFrozenCorpusAndWriteBaseline() throws Exception {
        Path root = projectRoot();
        Path dataset = root.resolve("eval/rag");
        var manifest = JSON.readTree(dataset.resolve("manifest.json").toFile());
        List<Passage> corpus = List.of(JSON.readValue(dataset.resolve("corpus.json").toFile(), Passage[].class));
        List<Example> examples = List.of(JSON.readValue(dataset.resolve("cases.json").toFile(), Example[].class));
        assertEquals(manifest.path("corpusSha256").asText(), sha(Files.readAllBytes(dataset.resolve("corpus.json"))));
        assertEquals(manifest.path("casesSha256").asText(), sha(Files.readAllBytes(dataset.resolve("cases.json"))));
        validateDataset(corpus, examples);
        String split = System.getProperty("rag.eval.split", "holdout");
        assertTrue(Set.of("dev", "holdout", "all").contains(split));
        examples = examples.stream().filter(sample -> "all".equals(split) || sample.split().equals(split)).toList();
        String caseId = System.getProperty("rag.eval.caseId");
        if (caseId != null) {
            assertTrue(caseId.matches("[a-z0-9-]+"), "案例 ID 格式不正确");
            examples = examples.stream().filter(sample -> sample.id().equals(caseId)).toList();
        }
        assertFalse(examples.isEmpty());
        boolean live = Boolean.getBoolean("rag.eval.live");
        int liveLimit = Integer.getInteger("rag.eval.liveLimit", 4);
        assertTrue(liveLimit >= 1 && liveLimit <= 10, "真实模型单次运行限额为 1～10 条");
        if (live) {
            for (String name : List.of("RAY_EVAL_BASE_URL", "RAY_EVAL_API_KEY", "RAY_EVAL_MODEL")) {
                assertNotNull(System.getenv(name), "真实模型评测缺少 " + name);
                assertFalse(System.getenv(name).isBlank(), "真实模型评测缺少 " + name);
            }
        }
        List<CaseResult> results = new ArrayList<>();
        var keyword = new BM25SearchAdapter(new CorpusBm25Index(corpus));
        int generated = 0;
        for (Example sample : examples) {
            results.add(evaluate(sample, "raw", keyword, false));
            boolean generate = live && generated < liveLimit;
            results.add(evaluate(sample, "context", keyword, generate));
            if (generate) generated++;
            System.out.printf("RAG eval case=%s generated=%s%n", sample.id(), generate);
        }
        if (examples.size() > 1 && examples.stream().anyMatch(sample -> !sample.relevantChunkIds().isEmpty())) {
            assertTrue(results.stream().anyMatch(result -> !result.hits().isEmpty()),
                    "整批可回答问题均无检索候选，请检查评测索引是否适配生产检索端口");
        }
        List<Summary> summaries = summaries(results);
        Report report = new Report(manifest.path("version").asText(), manifest.path("sourceRevision").asText(),
                System.getProperty("rag.eval.revision", "unknown"), sha((Files.readString(root.resolve(
                        "ray-agent-runtime/src/test/java/cn/ray/runtime/evaluation/RagBaselineEvaluationTest.java"))
                        + Files.readString(root.resolve("ray-agent-runtime/src/test/java/cn/ray/runtime/evaluation/CorpusBm25Index.java")))
                        .getBytes(StandardCharsets.UTF_8)), Instant.now().toString(),
                manifest.path("corpusSha256").asText(), manifest.path("casesSha256").asText(),
                "production-BM25-and-RRF-semantic-disabled", "test-only-in-memory-index", 12, 5,
                live ? System.getenv("RAY_EVAL_MODEL") : null,
                live ? "bounded-context-variant-only" : "not-run", summaries, results);
        Path output = root.resolve("ray-agent-runtime/target/evaluation");
        Files.createDirectories(output);
        String name = "rag-" + (caseId == null ? split : "case-" + caseId) + (live ? "-live" : "-offline");
        JSON.writerWithDefaultPrettyPrinter().writeValue(output.resolve(name + ".json").toFile(), report);
        Files.writeString(output.resolve(name + ".md"), markdown(report), StandardCharsets.UTF_8);
        assertEquals(examples.size() * 2, results.size());
        System.out.println("RAG evaluation report " + output.resolve(name + ".md"));
    }

    @Test void summaryKeepsAnswerableAndUnanswerableDenominatorsSeparate() {
        var hit = new Hit(1, "片段", 1, 1.0 / 61);
        var results = List.of(
                new CaseResult("a", "dev", "standalone", "raw", "a", "a", null, List.of(1L), List.of(hit),
                        List.of(1L), true, 1.0, 0.5, 0, null, List.of()),
                new CaseResult("b", "dev", "standalone", "raw", "b", "b", null, List.of(2L), List.of(),
                        List.of(), false, 0.0, 0.0, 0, null, List.of()),
                new CaseResult("c", "dev", "unanswerable", "raw", "c", "c", null, List.of(), List.of(hit),
                        List.of(1L), null, null, null, 0, null, List.of()));
        Summary all = summaries(results).stream().filter(value -> value.category().equals("all")).findFirst().orElseThrow();
        assertEquals(2, all.answerableCases());
        assertEquals(0.5, all.hitRateAt5());
        assertEquals(0.5, all.recallAt5());
        assertEquals(0.25, all.mrrAt5());
        assertEquals(1, all.unanswerableCases());
        assertEquals(1.0, all.unanswerableCandidateRate());
    }

    @Test void generationVerifierFlagsInvalidMarkersAndDoesNotGradeInfrastructureFailure() {
        var example = new Example("a", "dev", "standalone", "问题", List.of(), List.of(1L), List.of("事实"));
        var recording = new Recording();
        recording.onDelta("事实 [1]，无效引用 [999999999999999999999999]");
        var citations = List.of(new CitationAssembler.Citation(1, 1L, 1L, "资料", "事实", 0));
        Generation scored = recording.result(example, citations);
        assertEquals(1.0, scored.factCoverage());
        assertEquals(0.5, scored.citationMarkerPrecision());
        assertNull(scored.usage());
        recording.onError("模拟上游不可用");
        Generation failed = recording.result(example, citations);
        assertEquals("error", failed.status());
        assertNull(failed.factCoverage());
    }

    @Test void factVerifierIgnoresInlineCodeMarkersAndWhitespace() {
        var example = new Example("format", "dev", "standalone", "问题", List.of(), List.of(1L),
                List.of("关闭后不能再次 send"));
        var recording = new Recording();
        recording.onDelta("关闭后不能再次 `send`。\n");
        assertEquals(1.0, recording.result(example, List.of()).factCoverage());
    }

    @Test void localRelayPermissionIsLimitedToTheLiteralLoopbackHost() {
        var adapter = evaluationModel("http://127.0.0.1:3425/v1", true);
        assertEquals(true, ReflectionTestUtils.getField(adapter, "allowPrivateEndpoints"));
        assertThrows(IllegalArgumentException.class, () -> evaluationModel("http://192.168.1.1:3425/v1", true));
        assertThrows(IllegalArgumentException.class, () -> evaluationModel("https://example.com/v1", true));
        assertThrows(IllegalArgumentException.class, () -> evaluationModel("http://user:pass@127.0.0.1:3425/v1", true));
    }

    /** 本地中转开关仅在评测实例上生效，且限制为配置中明确给出的 127.0.0.1 地址。 */
    private static MiMoModelAdapter evaluationModel(String baseUrl, boolean localRelay) {
        var adapter = new MiMoModelAdapter();
        if (localRelay) {
            URI uri = URI.create(baseUrl);
            if (!"127.0.0.1".equals(uri.getHost()) || uri.getRawUserInfo() != null
                    || uri.getRawQuery() != null || uri.getRawFragment() != null) {
                throw new IllegalArgumentException("本地评测中转仅允许显式的 127.0.0.1 地址");
            }
            ReflectionTestUtils.setField(adapter, "allowPrivateEndpoints", true);
        }
        return adapter;
    }

    private static CaseResult evaluate(Example sample, String variant, BM25SearchAdapter keyword, boolean live) throws Exception {
        List<MessageEntity> previous = new ArrayList<>();
        for (int i = 0; i < sample.previousQuestions().size(); i++) {
            previous.add(MessageEntity.builder().id((long) sample.previousQuestions().size() - i)
                    .content(sample.previousQuestions().get(i)).build());
        }
        var resolved = "context".equals(variant) ? KnowledgeQueryContext.resolve(sample.question(), previous)
                : new KnowledgeQueryContext.Resolved(null, null);
        String query = resolved.retrievalQuery() == null ? sample.question() : resolved.retrievalQuery();
        List<Event> events = new ArrayList<>();
        events.add(new Event("query_context", 0, Map.of("expanded", resolved.retrievalQuery() != null)));
        List<CitationAssembler.Citation> citations;
        Generation generation = null;
        try (var retriever = new ObservedRetriever(keyword)) {
            if (live) {
                var cancellation = new ExecutionCancellation();
                var recording = new Recording();
                var settings = ModelConfig.builder().baseUrl(System.getenv("RAY_EVAL_BASE_URL"))
                        .apiKey(System.getenv("RAY_EVAL_API_KEY")).model(System.getenv("RAY_EVAL_MODEL")).build();
                var adapter = evaluationModel(System.getenv("RAY_EVAL_BASE_URL"), Boolean.getBoolean("rag.eval.localRelay"));
                new KnowledgeAnswerService(retriever, new CitationAssembler(), adapter, 12, 5, .45)
                        .answer(sample.question(), query, 1L, SCOPE, settings, cancellation, recording);
                if (!recording.done.await(30, TimeUnit.SECONDS)) {
                    recording.error = "timeout";
                    cancellation.cancel();
                }
                citations = List.copyOf(recording.citations);
                generation = recording.result(sample, citations);
            } else {
                retriever.retrieve(query, 1L, SCOPE, 12, .45, 5);
                citations = new CitationAssembler().assemble(retriever.hits).citations();
            }
            List<Hit> hits = retriever.hits.stream().map(chunk -> new Hit(chunk.getChunkId(), chunk.getDocumentTitle(),
                    chunk.getKeywordScore(), chunk.getRrfScore())).toList();
            List<Long> ids = hits.stream().map(Hit::chunkId).toList();
            long matches = sample.relevantChunkIds().stream().filter(ids::contains).count();
            boolean answerable = !sample.relevantChunkIds().isEmpty();
            double reciprocal = 0;
            for (int i = 0; i < ids.size(); i++) {
                if (sample.relevantChunkIds().contains(ids.get(i))) { reciprocal = 1.0 / (i + 1); break; }
            }
            events.add(new Event("retrieval", retriever.elapsedMs, Map.of("rankedChunkIds", ids, "scopeTags", SCOPE)));
            events.add(new Event("citation_assembly", retriever.elapsedMs,
                    Map.of("documentIds", citations.stream().map(CitationAssembler.Citation::documentId).toList())));
            events.add(new Event("generation", generation == null ? retriever.elapsedMs : generation.totalMs(),
                    Map.of("status", generation == null ? "not-run" : generation.status())));
            return new CaseResult(sample.id(), sample.split(), sample.category(), variant, sample.question(), query,
                    resolved.anchorMessageId(), sample.relevantChunkIds(), hits,
                    citations.stream().map(CitationAssembler.Citation::documentId).toList(),
                    answerable ? matches > 0 : null, answerable ? (double) matches / sample.relevantChunkIds().size() : null,
                    answerable ? reciprocal : null, retriever.elapsedMs, generation, events);
        }
    }

    /** 记录实际 HybridRetriever 调用的返回值，真实模型模式也只检索一次。 */
    private static final class ObservedRetriever extends HybridRetriever {
        private List<KnowledgeChunk> hits = List.of();
        private long elapsedMs;
        ObservedRetriever(BM25SearchAdapter keyword) { super(null, keyword); }
        @Override public List<KnowledgeChunk> retrieve(String query, Long user, Collection<String> scopes,
                                                       int candidateK, double minScore, int topK) {
            long start = System.nanoTime();
            hits = super.retrieve(query, user, scopes, candidateK, minScore, topK);
            elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            return hits;
        }
    }

    private static final class Recording implements KnowledgeStreamCallback {
        private final long start = System.nanoTime();
        private final CountDownLatch done = new CountDownLatch(1);
        private final StringBuilder text = new StringBuilder();
        private List<CitationAssembler.Citation> citations = List.of();
        private Long firstContentMs;
        private ModelChunk.TokenUsage usage;
        private boolean missed;
        private String error;
        @Override public synchronized void onDelta(String content) {
            if (firstContentMs == null && !content.isEmpty()) firstContentMs = elapsed();
            text.append(content);
        }
        @Override public void onCitations(List<CitationAssembler.Citation> values) { citations = List.copyOf(values); }
        @Override public void onMiss() { missed = true; }
        @Override public void onUsage(ModelChunk.TokenUsage value) { usage = value; }
        @Override public void onComplete() { done.countDown(); }
        @Override public void onError(String message) { error = "model-or-pipeline-error"; done.countDown(); }
        private long elapsed() { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start); }
        synchronized Generation result(Example sample, List<CitationAssembler.Citation> values) {
            String answer = text.toString();
            Double facts = sample.expectedFacts().isEmpty() || error != null ? null
                    : (double) sample.expectedFacts().stream()
                        .filter(fact -> normalizedFact(answer).contains(normalizedFact(fact))).count() / sample.expectedFacts().size();
            var marker = CITATION_MARKER.matcher(answer);
            int total = 0, relevant = 0;
            while (marker.find()) {
                total++;
                String number = marker.group(1);
                if (values.stream().anyMatch(value -> Integer.toString(value.index()).equals(number)
                        && sample.relevantChunkIds().contains(value.documentId()))) relevant++;
            }
            return new Generation(error != null ? "error" : missed ? "miss" : "completed", answer,
                    firstContentMs, elapsed(), usage, facts, total == 0 ? null : (double) relevant / total, error);
        }
    }

    private static String normalizedFact(String value) {
        return value.replace("`", "").replaceAll("\\s+", "");
    }

    private static void validateDataset(List<Passage> corpus, List<Example> examples) throws Exception {
        Set<Long> chunks = new HashSet<>();
        for (Passage passage : corpus) {
            assertTrue(chunks.add(passage.id()), "重复语料 ID");
            assertEquals(passage.textSha256(), sha(passage.text().getBytes(StandardCharsets.UTF_8)));
            assertTrue(passage.startLine() > 0 && passage.endLine() >= passage.startLine());
        }
        Set<String> ids = new HashSet<>();
        Set<String> questions = new HashSet<>();
        for (Example sample : examples) {
            assertTrue(ids.add(sample.id()), "重复案例 ID");
            assertTrue(questions.add(sample.question()), "开发集与留出集出现重复问题");
            assertTrue(Set.of("dev", "holdout").contains(sample.split()));
            assertTrue(chunks.containsAll(sample.relevantChunkIds()), "标注引用了不存在的片段");
            String evidence = corpus.stream().filter(passage -> sample.relevantChunkIds().contains(passage.id()))
                    .map(Passage::text).collect(java.util.stream.Collectors.joining("\n"));
            for (String fact : sample.expectedFacts()) assertTrue(evidence.contains(fact), "预期事实缺少语料依据");
        }
    }

    private static List<Summary> summaries(List<CaseResult> results) {
        List<Summary> summaries = new ArrayList<>();
        for (String split : List.of("dev", "holdout")) {
            for (String category : List.of("all", "standalone", "followup", "unanswerable")) {
                for (String variant : List.of("raw", "context")) {
                    var group = results.stream().filter(row -> row.split().equals(split) && row.variant().equals(variant)
                            && (category.equals("all") || category.equals(row.category()))).toList();
                    if (group.isEmpty()) continue;
                    var answerable = group.stream().filter(row -> !row.relevantChunkIds().isEmpty()).toList();
                    var absent = group.stream().filter(row -> row.relevantChunkIds().isEmpty()).toList();
                    summaries.add(new Summary(split, category, variant, answerable.size(),
                            answerable.isEmpty() ? null : answerable.stream().mapToDouble(row -> row.hitAt5() ? 1 : 0).average().orElseThrow(),
                            answerable.isEmpty() ? null : answerable.stream().mapToDouble(CaseResult::recallAt5).average().orElseThrow(),
                            answerable.isEmpty() ? null : answerable.stream().mapToDouble(CaseResult::reciprocalRankAt5).average().orElseThrow(),
                            absent.size(), absent.isEmpty() ? null
                            : absent.stream().mapToDouble(row -> row.hits().isEmpty() ? 0 : 1).average().orElseThrow()));
                }
            }
        }
        return summaries;
    }

    private static String markdown(Report report) {
        StringBuilder text = new StringBuilder("# RAG 语料基线\n\n")
                .append("真实仓库文档片段，手工标注问题。生产 BM25 与 RRF 使用内存倒排表，语义向量检索未运行。\n\n")
                .append("- 数据版本 `").append(report.datasetVersion()).append("`\n")
                .append("- 代码提交 `").append(report.codeRevision()).append("`\n")
                .append("- 模型生成覆盖 `").append(report.generationCoverage()).append("`\n\n")
                .append("| 切分 | 类别 | 查询版本 | 可回答数 | Hit@5 | Recall@5 | MRR@5 | 无答案数 | 无答案仍有候选比例 |\n")
                .append("| --- | --- | --- | --- | --- | --- | --- | --- | --- |\n");
        for (Summary summary : report.summaries()) text.append("| ").append(summary.split()).append(" | ")
                .append(summary.category()).append(" | ").append(summary.variant()).append(" | ")
                .append(summary.answerableCases()).append(" | ").append(summary.hitRateAt5()).append(" | ")
                .append(summary.recallAt5()).append(" | ").append(summary.mrrAt5()).append(" | ")
                .append(summary.unanswerableCases()).append(" | ").append(summary.unanswerableCandidateRate()).append(" |\n");
        text.append("\n## 检索失败与排名靠后的案例\n\n");
        for (CaseResult row : report.results()) {
            if (row.reciprocalRankAt5() != null && row.reciprocalRankAt5() < 1) {
                text.append("- `").append(row.caseId()).append(" / ").append(row.variant()).append("` 期望 ")
                        .append(row.relevantChunkIds()).append("，实际 ").append(row.hits().stream().map(Hit::chunkId).toList()).append("\n");
            }
        }
        text.append("\n完整输入、检索查询、主题消息 ID、候选排名与阶段记录见同名 JSON。可按 caseId 读取数据集并重跑同一切分。\n\n")
                .append("引用指标只核对标注来源，事实覆盖使用字面匹配，均需人工复核。缺少供应商 usage 时 Token 用量为空，费用未换算。\n")
                .append("离线模式下模型答案、首字延迟、Token 用量和回答质量均未测量。当前检索耗时包含测试调度与 JVM 预热，不能当作线上延迟。\n");
        return text.toString();
    }

    private static Path projectRoot() {
        Path path = Path.of("").toAbsolutePath();
        while (path != null && !Files.isRegularFile(path.resolve("eval/rag/manifest.json"))) path = path.getParent();
        assertNotNull(path, "找不到 eval/rag/manifest.json");
        return path;
    }

    private static String sha(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
