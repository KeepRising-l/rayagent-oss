package cn.ray.agent.evaluation;

import cn.ray.agent.client.EmbeddingClient;
import cn.ray.agent.service.kb.eval.RagEvaluator;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class Cmrc2018AblationEvaluationTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void metricCalculationMatchesStandardIrDefinitions() {
        // 标准分块为 [10, 20]，模型召回前 5 名为 [99, 10, 88, 20, 77]（第 2 名和第 4 名命中）
        RagEvaluator.CaseScore score = RagEvaluator.computeCaseScore(
                List.of(99L, 10L, 88L, 20L, 77L),
                List.of(10L, 20L)
        );
        assertEquals(0.0, score.hitAt1());
        assertEquals(1.0, score.hitAt3());
        assertEquals(1.0, score.hitAt5());
        assertEquals(0.5, score.mrrAt5(), 1e-6, "首个命中排第 2 名，MRR@5 应为 1/2 = 0.5");
        assertTrue(score.ndcgAt5() > 0.6 && score.ndcgAt5() < 0.7);
    }

    @Test
    void cmrc2018FrozenDatasetPassesHashCheckAndRunsFourWayAblation() throws Exception {
        Path datasetDir = Path.of("eval/rag/cmrc2018");
        JsonNode manifest = JSON.readTree(datasetDir.resolve("manifest.json").toFile());
        byte[] corpusBytes = Files.readAllBytes(datasetDir.resolve("corpus.json"));
        byte[] casesBytes = Files.readAllBytes(datasetDir.resolve("cases.json"));

        assertEquals(manifest.path("corpusSha256").asText(), sha256Hex(corpusBytes), "CMRC2018 语料哈希校验失败");
        assertEquals(manifest.path("casesSha256").asText(), sha256Hex(casesBytes), "CMRC2018 题库哈希校验失败");

        List<RagEvaluator.CorpusChunk> corpus = List.of(JSON.readValue(corpusBytes, RagEvaluator.CorpusChunk[].class));
        List<RagEvaluator.EvalCase> cases = List.of(JSON.readValue(casesBytes, RagEvaluator.EvalCase[].class));
        assertEquals(168, corpus.size());
        assertEquals(150, cases.size());

        RagEvaluator evaluator = new RagEvaluator();
        List<RagEvaluator.PipelineSummary> summaries = evaluator.runFourWayAblation(
                corpus, cases, EmbeddingClient::localFeatureHashVector, 12, 5);

        assertEquals(4, summaries.size());
        RagEvaluator.PipelineSummary fullPipeline = summaries.get(3);
        assertTrue(fullPipeline.hitAt5() > 0.85, "CMRC2018 150 题完整混合精排管线 Hit@5 应高于 85%，实际=" + fullPipeline.hitAt5());
        assertTrue(fullPipeline.mrrAt5() > 0.75, "CMRC2018 150 题完整混合精排管线 MRR@5 应高于 75%，实际=" + fullPipeline.mrrAt5());

        // 输出直观的 Markdown 消融报告供随时查阅
        StringBuilder md = new StringBuilder("# CMRC2018 四路消融评测报告（168 分块 / 150 题）\n\n");
        md.append("| 检索管线 | 题量 | Hit@1 | Hit@3 | Hit@5 | MRR@5 | NDCG@5 | 单题均耗(ms) |\n");
        md.append("| :--- | :---: | :---: | :---: | :---: | :---: | :---: | :---: |\n");
        for (RagEvaluator.PipelineSummary s : summaries) {
            md.append(String.format("| %s | %d | %.4f | %.4f | %.4f | %.4f | %.4f | %.2f |\n",
                    s.pipelineName(), s.totalCases(), s.hitAt1(), s.hitAt3(), s.hitAt5(),
                    s.mrrAt5(), s.ndcgAt5(), s.avgLatencyMs()));
        }
        Path outDir = Path.of("target/evaluation");
        Files.createDirectories(outDir);
        Files.writeString(outDir.resolve("cmrc2018-ablation.md"), md.toString(), StandardCharsets.UTF_8);

        // 回归门槛（报告先落盘再断言，门槛失败时仍可打开报告看具体退化在哪一路）：
        // 1) 绝对门槛：贴近当前实测值（Hit@1 78.00% / MRR@5 0.8772）并留约 3pt 余量，检索质量明显倒退时 CI 直接变红
        assertTrue(fullPipeline.hitAt1() >= 0.75, "完整管线 Hit@1 不应低于 75%，实际=" + fullPipeline.hitAt1());
        assertTrue(fullPipeline.mrrAt5() >= 0.85, "完整管线 MRR@5 不应低于 0.85，实际=" + fullPipeline.mrrAt5());
        // 2) 相对门槛：完整方案必须严格优于纯向量基线，证明"双路混合 + 精排"确实带来增益而不是摆设
        RagEvaluator.PipelineSummary denseOnly = summaries.get(0);
        assertTrue(fullPipeline.hitAt1() > denseOnly.hitAt1(),
                "完整管线 Hit@1 应优于纯向量基线：full=" + fullPipeline.hitAt1() + " dense=" + denseOnly.hitAt1());
        assertTrue(fullPipeline.mrrAt5() > denseOnly.mrrAt5(),
                "完整管线 MRR@5 应优于纯向量基线：full=" + fullPipeline.mrrAt5() + " dense=" + denseOnly.mrrAt5());
    }

    private static String sha256Hex(byte[] bytes) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(md.digest(bytes));
    }
}
