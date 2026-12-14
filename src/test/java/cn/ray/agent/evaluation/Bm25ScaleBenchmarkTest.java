package cn.ray.agent.evaluation;

import cn.ray.agent.mapper.Bm25IndexMapper;
import cn.ray.agent.model.RagChunk;
import cn.ray.agent.service.kb.rag.Bm25Searcher;
import cn.ray.agent.service.kb.rag.Bm25Tokenizer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 大规模分块（支持 5~10 万分块压测）下的 BM25 SQL 改造前后性能与结果一致性对照基准测试。
 *
 * 日常 mvn test 默认按 2,000 分块快速验证（<2s）；
 * 传入 -Dbenchmark.chunks=50000 或 100000 时跑全量高基数压测并生成对比报告。
 */
@SpringBootTest
@ActiveProfiles("test")
class Bm25ScaleBenchmarkTest {

    private static final long BENCHMARK_USER_ID = 7001L;
    private static final long NOISE_USER_ID = 7002L;
    private static final int TERMS_PER_CHUNK = 16;
    private static final int VOCAB_SIZE = 2000;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private Bm25IndexMapper bm25Mapper;

    @Autowired
    private Bm25Searcher bm25Searcher;

    @AfterEach
    void cleanupBenchmarkRows() {
        jdbcTemplate.update("DELETE FROM bm25_index WHERE user_id IN (?, ?)", BENCHMARK_USER_ID, NOISE_USER_ID);
        jdbcTemplate.update("DELETE FROM document_chunk WHERE user_id IN (?, ?)", BENCHMARK_USER_ID, NOISE_USER_ID);
        jdbcTemplate.update("DELETE FROM document WHERE user_id IN (?, ?)", BENCHMARK_USER_ID, NOISE_USER_ID);
    }

    @Test
    void benchmarkLegacyGroupBySqlVersusPrecomputedTokenCountSql() throws Exception {
        int targetChunks = Math.max(500, Integer.getInteger("benchmark.chunks", 2000));
        int docsPerUser = Math.min(500, Math.max(20, targetChunks / 50));

        SeedSummary seed = seedScaleCorpus(targetChunks, docsPerUser);
        assertEquals(targetChunks, bm25Mapper.getCorpusStats(BENCHMARK_USER_ID).totalChunks());

        List<String> queries = List.of(
                "outbox skip_locked lease_token",
                "bm25 token_count pgvector",
                "react loop_guard ssrf",
                "redis lua rate_limit",
                "sse heartbeat stream cancel",
                "kb_search citation rerank",
                "rabbitmq dlx confirm",
                "threadpool caller_runs",
                "term0042 term0105 term0888",
                "term0007 term0311 term1499"
        );

        // 预热 JIT 与数据库缓存，保证计时排除冷启动干扰
        for (int i = 0; i < 3; i++) {
            String warmQ = queries.get(i % queries.size());
            legacyBm25Search(warmQ, 12, BENCHMARK_USER_ID);
            bm25Searcher.search(warmQ, 12, BENCHMARK_USER_ID, List.of());
        }

        // 先校验改造前后返回结果的 Top-K 排名与 calibratedScore 完全一致
        for (String q : queries) {
            List<RagChunk> legacyRes = legacyBm25Search(q, 12, BENCHMARK_USER_ID);
            List<RagChunk> optimizedRes = bm25Searcher.search(q, 12, BENCHMARK_USER_ID, List.of());
            assertEquals(legacyRes.size(), optimizedRes.size(), "命中条数应一致 query=" + q);
            for (int idx = 0; idx < legacyRes.size(); idx++) {
                assertEquals(legacyRes.get(idx).getChunkId(), optimizedRes.get(idx).getChunkId(),
                        "Top-K chunkId 排名应完全一致 query=" + q + " pos=" + idx);
                assertEquals(legacyRes.get(idx).getKeywordScore(), optimizedRes.get(idx).getKeywordScore(), 1e-9,
                        "BM25 校准分应完全一致 query=" + q + " pos=" + idx);
            }
        }

        // 正式计时对比：每条 query 跑 3 轮，共 30 次真实检索（交叉顺序避免缓存偏向一方）
        int rounds = 3;
        List<Double> legacyLatenciesMs = new ArrayList<>(queries.size() * rounds);
        List<Double> optimizedLatenciesMs = new ArrayList<>(queries.size() * rounds);
        double legacyStatsTotalMs = 0, optStatsTotalMs = 0;
        double legacyDfTotalMs = 0, optDfTotalMs = 0;
        double legacyPostingsTotalMs = 0, optPostingsTotalMs = 0;

        for (int r = 0; r < rounds; r++) {
            for (String q : queries) {
                long t0 = System.nanoTime();
                PhaseBreakdown legacyRes = legacyBm25SearchTimed(q, 12, BENCHMARK_USER_ID);
                long t1 = System.nanoTime();
                legacyLatenciesMs.add((t1 - t0) / 1_000_000.0);
                legacyStatsTotalMs += legacyRes.statsMs();
                legacyDfTotalMs += legacyRes.dfMs();
                legacyPostingsTotalMs += legacyRes.postingsMs();
                assertFalse(legacyRes.chunks().isEmpty());

                long t2 = System.nanoTime();
                PhaseBreakdown optRes = optimizedBm25SearchTimed(q, 12, BENCHMARK_USER_ID);
                long t3 = System.nanoTime();
                optimizedLatenciesMs.add((t3 - t2) / 1_000_000.0);
                optStatsTotalMs += optRes.statsMs();
                optDfTotalMs += optRes.dfMs();
                optPostingsTotalMs += optRes.postingsMs();
                assertFalse(optRes.chunks().isEmpty());
            }
        }

        int totalRuns = queries.size() * rounds;
        Stats legacyStats = summarize(legacyLatenciesMs);
        Stats optStats = summarize(optimizedLatenciesMs);
        double speedup = optStats.avgMs() > 0 ? legacyStats.avgMs() / optStats.avgMs() : 1.0;

        String legacyPlan = explainQuery(
                "SELECT COUNT(*), COALESCE(AVG(chunk_len), 1.0) FROM (SELECT SUM(tf) AS chunk_len FROM bm25_index WHERE user_id = "
                        + BENCHMARK_USER_ID + " GROUP BY chunk_id) s");
        String optPlan = explainQuery(
                "SELECT COALESCE(SUM(chunk_count), 0), "
                        + "CASE WHEN COALESCE(SUM(chunk_count), 0) > 0 THEN CAST(SUM(total_tokens) AS DOUBLE PRECISION) / SUM(chunk_count) ELSE 1.0 END "
                        + "FROM document WHERE user_id = " + BENCHMARK_USER_ID + " AND is_deleted = FALSE AND status = 'READY'");
        String legacyPostingsPlan = explainQuery(
                "SELECT bi.chunk_id, dc.document_id, bi.term, bi.tf, cl.chunk_len "
                        + "FROM bm25_index bi JOIN document_chunk dc ON dc.id = bi.chunk_id JOIN document d ON d.id = dc.document_id "
                        + "JOIN (SELECT chunk_id, SUM(tf) AS chunk_len FROM bm25_index WHERE user_id = " + BENCHMARK_USER_ID + " GROUP BY chunk_id) cl "
                        + "  ON cl.chunk_id = bi.chunk_id "
                        + "WHERE bi.user_id = " + BENCHMARK_USER_ID + " AND d.is_deleted = FALSE AND d.status = 'READY' "
                        + "AND bi.term IN ('outbox', 'skip_locked', 'lease_token')");
        String optPostingsPlan = explainQuery(
                "SELECT p.chunk_id, dc.document_id, p.term, p.tf, dc.token_count "
                        + "FROM ("
                        + "SELECT chunk_id, term, tf FROM bm25_index WHERE user_id = " + BENCHMARK_USER_ID + " AND term = 'outbox' "
                        + "UNION ALL SELECT chunk_id, term, tf FROM bm25_index WHERE user_id = " + BENCHMARK_USER_ID + " AND term = 'skip_locked' "
                        + "UNION ALL SELECT chunk_id, term, tf FROM bm25_index WHERE user_id = " + BENCHMARK_USER_ID + " AND term = 'lease_token'"
                        + ") p JOIN document_chunk dc ON dc.id = p.chunk_id JOIN document d ON d.id = dc.document_id "
                        + "WHERE d.is_deleted = FALSE AND d.status = 'READY'");

        StringBuilder report = new StringBuilder();
        report.append("# BM25 规模化检索优化前后基准对比报告\n\n");
        report.append(String.format("- **基准规模**：`%d` 个主库有效分块（`%d` 行 `bm25_index` 倒排记录，含额外 `%d` 行软删/隔离噪声数据）\n",
                seed.readyChunks(), seed.totalPostingRows(), seed.noisePostingRows()));
        report.append(String.format("- **测试轮次**：10 组多词查询 × 3 轮 = %d 次端到端检索（延迟物化回表 Top-12）\n", totalRuns));
        report.append("- **结果一致性**：Top-12 `chunkId` 与分数误差 `< 1e-9`（**100% 等价**）\n\n");
        report.append("| 方案版本 | 端到端 Avg (ms) | P50 (ms) | P95 (ms) | Max (ms) | 加速比 |\n");
        report.append("| :--- | :---: | :---: | :---: | :---: | :---: |\n");
        report.append(String.format("| 改造前：双次全量 `GROUP BY chunk_id` | %.2f | %.2f | %.2f | %.2f | 1.00x |\n",
                legacyStats.avgMs(), legacyStats.p50Ms(), legacyStats.p95Ms(), legacyStats.maxMs()));
        report.append(String.format("| 改造后：预存 `token_count` 直读 | %.2f | %.2f | %.2f | %.2f | %.2fx |\n\n",
                optStats.avgMs(), optStats.p50Ms(), optStats.p95Ms(), optStats.maxMs(), speedup));
        report.append("## 分步骤均值拆解 (ms)\n\n");
        report.append("| 步骤 | 改造前 Avg (ms) | 改造后 Avg (ms) |\n");
        report.append("| :--- | :---: | :---: |\n");
        report.append(String.format("| 1. getCorpusStats | %.2f | %.2f |\n", legacyStatsTotalMs / totalRuns, optStatsTotalMs / totalRuns));
        report.append(String.format("| 2. listDocumentFrequencies | %.2f | %.2f |\n", legacyDfTotalMs / totalRuns, optDfTotalMs / totalRuns));
        report.append(String.format("| 3. searchPostings | %.2f | %.2f |\n\n", legacyPostingsTotalMs / totalRuns, optPostingsTotalMs / totalRuns));
        report.append("## 执行计划采样对比\n\n");
        report.append("### 改造前 `getCorpusStats`\n```sql\n").append(legacyPlan).append("\n```\n\n");
        report.append("### 改造后 `getCorpusStats`\n```sql\n").append(optPlan).append("\n```\n\n");
        report.append("### 改造前 `searchPostings`\n```sql\n").append(legacyPostingsPlan).append("\n```\n\n");
        report.append("### 改造后 `searchPostings`\n```sql\n").append(optPostingsPlan).append("\n```\n");

        Path outDir = Path.of("target/evaluation");
        Files.createDirectories(outDir);
        Files.writeString(outDir.resolve("bm25-scale-benchmark-" + targetChunks + ".md"),
                report.toString(), StandardCharsets.UTF_8);

        // 大规模（>=10000 分块）下新版必须在延迟上显著优于双次 GROUP BY 全扫
        if (targetChunks >= 10000) {
            assertTrue(optStats.avgMs() < legacyStats.avgMs(),
                    String.format("大规模下预存 token_count 应明显快于双次 GROUP BY: old=%.2fms, new=%.2fms",
                            legacyStats.avgMs(), optStats.avgMs()));
        }
    }

    private SeedSummary seedScaleCorpus(int targetChunks, int docsPerUser) throws Exception {
        long startNs = System.nanoTime();
        List<Long> readyDocIds = new ArrayList<>(docsPerUser);
        for (int i = 0; i < docsPerUser; i++) {
            jdbcTemplate.update(
                    "INSERT INTO document (user_id, title, file_name, tag, status, ingest_version, is_deleted) VALUES (?, ?, ?, ?, 'READY', 1, FALSE)",
                    BENCHMARK_USER_ID, "压测技术文档-" + i, "bench-" + i + ".md", i % 2 == 0 ? "架构" : "源码");
        }
        readyDocIds.addAll(jdbcTemplate.queryForList(
                "SELECT id FROM document WHERE user_id = ? ORDER BY id ASC", Long.class, BENCHMARK_USER_ID));

        // 另插入 1 条软删文档与 1 个噪声用户文档，验证隔离性与不被污染
        jdbcTemplate.update(
                "INSERT INTO document (user_id, title, file_name, tag, status, ingest_version, is_deleted) VALUES (?, ?, ?, ?, 'READY', 1, TRUE)",
                BENCHMARK_USER_ID, "已删除脏文档", "deleted.md", "架构");
        Long deletedDocId = jdbcTemplate.queryForObject(
                "SELECT id FROM document WHERE user_id = ? AND is_deleted = TRUE", Long.class, BENCHMARK_USER_ID);

        jdbcTemplate.update(
                "INSERT INTO document (user_id, title, file_name, tag, status, ingest_version, is_deleted) VALUES (?, ?, ?, ?, 'READY', 1, FALSE)",
                NOISE_USER_ID, "其他租户文档", "other.md", "架构");
        Long otherUserDocId = jdbcTemplate.queryForObject(
                "SELECT id FROM document WHERE user_id = ?", Long.class, NOISE_USER_ID);

        String[] specialTerms = {
                "outbox", "skip_locked", "lease_token", "bm25", "token_count", "pgvector",
                "react", "loop_guard", "ssrf", "redis", "lua", "rate_limit",
                "sse", "heartbeat", "stream", "cancel", "kb_search", "citation",
                "rerank", "rabbitmq", "dlx", "confirm", "threadpool", "caller_runs"
        };

        long totalPostings = 0;
        long noisePostings = 0;

        try (Connection conn = dataSource.getConnection()) {
            boolean origAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);

            List<Long> insertedChunkIds = new ArrayList<>(targetChunks);
            List<int[]> chunkTermIndices = new ArrayList<>(targetChunks);
            List<int[]> chunkTermTfs = new ArrayList<>(targetChunks);

            String chunkSql = "INSERT INTO document_chunk (document_id, user_id, content, chunk_index, chunk_type, token_count) VALUES (?, ?, ?, ?, 'paragraph', ?)";
            try (PreparedStatement ps = conn.prepareStatement(chunkSql, Statement.RETURN_GENERATED_KEYS)) {
                for (int c = 0; c < targetChunks; c++) {
                    long docId = readyDocIds.get(c % readyDocIds.size());
                    int[] terms = new int[TERMS_PER_CHUNK];
                    int[] tfs = new int[TERMS_PER_CHUNK];
                    int tokenSum = 0;
                    StringBuilder content = new StringBuilder(128);
                    content.append("分块#").append(c).append(' ');
                    for (int t = 0; t < TERMS_PER_CHUNK; t++) {
                        int vocabIdx;
                        if (t == 0 && c % 25 == 0) {
                            vocabIdx = -(1 + ((c / 25) % specialTerms.length));
                        } else if (t < 4) {
                            // 高频共现词（集中在前 40 个词，模拟真实语料 Zipf 倾斜分布）
                            vocabIdx = (c * 7 + t * 13) % 40;
                        } else {
                            vocabIdx = 40 + ((c * 31 + t * 97) % (VOCAB_SIZE - 40));
                        }
                        int tf = (t % 5 == 0) ? 2 : 1;
                        terms[t] = vocabIdx;
                        tfs[t] = tf;
                        tokenSum += tf;
                        if (t < 4) {
                            String word = vocabIdx < 0 ? specialTerms[-vocabIdx - 1] : String.format("term%04d", vocabIdx);
                            content.append(word).append(' ');
                        }
                    }
                    chunkTermIndices.add(terms);
                    chunkTermTfs.add(tfs);

                    ps.setLong(1, docId);
                    ps.setLong(2, BENCHMARK_USER_ID);
                    ps.setString(3, content.toString());
                    ps.setInt(4, c);
                    ps.setInt(5, tokenSum);
                    ps.addBatch();

                    if ((c + 1) % 2000 == 0 || c == targetChunks - 1) {
                        ps.executeBatch();
                        try (ResultSet keys = ps.getGeneratedKeys()) {
                            while (keys.next()) {
                                insertedChunkIds.add(keys.getLong(1));
                            }
                        }
                        conn.commit();
                    }
                }
            }

            assertEquals(targetChunks, insertedChunkIds.size());

            // 批量写入主语料 bm25_index（注意每个 chunk 内去重词项避免同词多行）
            String bm25Sql = "INSERT INTO bm25_index (chunk_id, user_id, term, tf) VALUES (?, ?, ?, ?)";
            try (PreparedStatement ps = conn.prepareStatement(bm25Sql)) {
                int batchOps = 0;
                for (int c = 0; c < targetChunks; c++) {
                    long chunkId = insertedChunkIds.get(c);
                    int[] terms = chunkTermIndices.get(c);
                    int[] tfs = chunkTermTfs.get(c);
                    Map<String, Integer> dedup = new LinkedHashMap<>();
                    for (int t = 0; t < TERMS_PER_CHUNK; t++) {
                        int v = terms[t];
                        String termStr = v < 0 ? specialTerms[-v - 1] : String.format("term%04d", v);
                        dedup.merge(termStr, tfs[t], Integer::sum);
                    }
                    for (Map.Entry<String, Integer> entry : dedup.entrySet()) {
                        ps.setLong(1, chunkId);
                        ps.setLong(2, BENCHMARK_USER_ID);
                        ps.setString(3, entry.getKey());
                        ps.setInt(4, entry.getValue());
                        ps.addBatch();
                        totalPostings++;
                        batchOps++;
                        if (batchOps % 5000 == 0) {
                            ps.executeBatch();
                            conn.commit();
                        }
                    }
                }
                if (batchOps % 5000 != 0) {
                    ps.executeBatch();
                    conn.commit();
                }
            }

            // 补充噪声用户与软删文档分块，确保查询计划不能省略租户和状态过滤
            noisePostings = insertNoiseChunks(conn, deletedDocId, BENCHMARK_USER_ID, 50)
                    + insertNoiseChunks(conn, otherUserDocId, NOISE_USER_ID, 200);
            conn.commit();
            conn.setAutoCommit(origAutoCommit);
        }

        // 回填预汇总统计列，与生产 IngestionService.processTask -> markReady 行为完全一致
        jdbcTemplate.update("""
                UPDATE document d
                SET chunk_count = (SELECT COUNT(*) FROM document_chunk dc WHERE dc.document_id = d.id AND dc.token_count > 0),
                    total_tokens = (SELECT COALESCE(SUM(dc.token_count), 0) FROM document_chunk dc WHERE dc.document_id = d.id)
                WHERE user_id IN (?, ?)
                """, BENCHMARK_USER_ID, NOISE_USER_ID);

        double seedSec = (System.nanoTime() - startNs) / 1_000_000_000.0;
        System.out.printf("[Bm25ScaleBenchmark] Seeded chunks=%d, postings=%d (noise=%d) in %.2fs%n",
                targetChunks, totalPostings, noisePostings, seedSec);
        return new SeedSummary(targetChunks, totalPostings, noisePostings);
    }

    private long insertNoiseChunks(Connection conn, long docId, long userId, int count) throws Exception {
        List<Long> cids = new ArrayList<>(count);
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO document_chunk (document_id, user_id, content, chunk_index, chunk_type, token_count) VALUES (?, ?, ?, ?, 'paragraph', 3)",
                Statement.RETURN_GENERATED_KEYS)) {
            for (int i = 0; i < count; i++) {
                ps.setLong(1, docId);
                ps.setLong(2, userId);
                ps.setString(3, "outbox skip_locked term0001 噪声内容 " + i);
                ps.setInt(4, i);
                ps.addBatch();
            }
            ps.executeBatch();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                while (keys.next()) {
                    cids.add(keys.getLong(1));
                }
            }
        }
        long rows = 0;
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO bm25_index (chunk_id, user_id, term, tf) VALUES (?, ?, ?, ?)")) {
            for (Long cid : cids) {
                for (String term : List.of("outbox", "skip_locked", "term0001")) {
                    ps.setLong(1, cid);
                    ps.setLong(2, userId);
                    ps.setString(3, term);
                    ps.setInt(4, 1);
                    ps.addBatch();
                    rows++;
                }
            }
            ps.executeBatch();
        }
        return rows;
    }

    /**
     * 严格复刻改造前 Bm25IndexMapper.xml（双次 GROUP BY chunk_id）的基准实现。
     */
    private List<RagChunk> legacyBm25Search(String query, int topK, long userId) {
        return legacyBm25SearchTimed(query, topK, userId).chunks();
    }

    private PhaseBreakdown legacyBm25SearchTimed(String query, int topK, long userId) {
        Set<String> queryTerms = new LinkedHashSet<>(Bm25Tokenizer.tokenize(query));
        if (queryTerms.isEmpty()) {
            return new PhaseBreakdown(List.of(), 0, 0, 0);
        }
        long t0 = System.nanoTime();
        Bm25IndexMapper.CorpusStats corpusStats = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) AS totalChunks,
                       COALESCE(AVG(CAST(chunk_len AS DOUBLE PRECISION)), 1.0) AS avgChunkLength
                FROM (
                    SELECT bi.chunk_id, SUM(bi.tf) AS chunk_len
                    FROM bm25_index bi
                    JOIN document_chunk dc ON dc.id = bi.chunk_id
                    JOIN document d ON d.id = dc.document_id
                    WHERE bi.user_id = ?
                      AND d.is_deleted = FALSE
                      AND d.status = 'READY'
                    GROUP BY bi.chunk_id
                ) stats
                """,
                (rs, rowNum) -> new Bm25IndexMapper.CorpusStats(rs.getLong(1), rs.getDouble(2)),
                userId);
        long t1 = System.nanoTime();
        long totalChunks = corpusStats == null ? 0 : corpusStats.totalChunks();
        double avgLen = corpusStats == null ? 1.0 : corpusStats.avgChunkLength();
        if (totalChunks <= 0) {
            return new PhaseBreakdown(List.of(), (t1 - t0) / 1e6, 0, 0);
        }

        String placeholders = queryTerms.stream().map(t -> "?").collect(Collectors.joining(","));
        List<Object> dfArgs = new ArrayList<>();
        dfArgs.add(userId);
        dfArgs.addAll(queryTerms);

        long t2 = System.nanoTime();
        Map<String, Integer> dfMap = new HashMap<>();
        jdbcTemplate.query(
                "SELECT bi.term AS term, COUNT(DISTINCT bi.chunk_id) AS df "
                        + "FROM bm25_index bi "
                        + "JOIN document_chunk dc ON dc.id = bi.chunk_id "
                        + "JOIN document d ON d.id = dc.document_id "
                        + "WHERE bi.user_id = ? AND d.is_deleted = FALSE AND d.status = 'READY' "
                        + "AND bi.term IN (" + placeholders + ") GROUP BY bi.term",
                rs -> {
                    dfMap.put(rs.getString("term"), rs.getInt("df"));
                },
                dfArgs.toArray());
        long t3 = System.nanoTime();

        List<Object> postingArgs = new ArrayList<>();
        postingArgs.add(userId);
        postingArgs.add(userId);
        postingArgs.addAll(queryTerms);

        String legacyPostingsSql = "SELECT bi.chunk_id AS chunkId, dc.document_id AS documentId, "
                + "bi.term AS term, bi.tf AS tf, cl.chunk_len AS chunkLength "
                + "FROM bm25_index bi "
                + "JOIN document_chunk dc ON dc.id = bi.chunk_id "
                + "JOIN document d ON d.id = dc.document_id "
                + "JOIN (SELECT chunk_id, SUM(tf) AS chunk_len FROM bm25_index WHERE user_id = ? GROUP BY chunk_id) cl "
                + "  ON cl.chunk_id = bi.chunk_id "
                + "WHERE bi.user_id = ? AND d.is_deleted = FALSE AND d.status = 'READY' "
                + "AND bi.term IN (" + placeholders + ")";

        long t4 = System.nanoTime();
        List<Bm25IndexMapper.PostingHit> postings = jdbcTemplate.query(
                legacyPostingsSql,
                (rs, rowNum) -> new Bm25IndexMapper.PostingHit(
                        rs.getLong("chunkId"),
                        rs.getLong("documentId"),
                        rs.getString("term"),
                        rs.getInt("tf"),
                        rs.getInt("chunkLength")),
                postingArgs.toArray());
        long t5 = System.nanoTime();

        List<RagChunk> out = finishScoringAndMaterialize(postings, dfMap, totalChunks, avgLen, queryTerms.size(), topK);
        return new PhaseBreakdown(out, (t1 - t0) / 1e6, (t3 - t2) / 1e6, (t5 - t4) / 1e6);
    }

    private PhaseBreakdown optimizedBm25SearchTimed(String query, int topK, long userId) {
        Set<String> queryTerms = new LinkedHashSet<>(Bm25Tokenizer.tokenize(query));
        if (queryTerms.isEmpty()) {
            return new PhaseBreakdown(List.of(), 0, 0, 0);
        }
        long t0 = System.nanoTime();
        Bm25IndexMapper.CorpusStats stats = bm25Mapper.getCorpusStats(userId);
        long t1 = System.nanoTime();
        if (stats == null || stats.totalChunks() <= 0) {
            return new PhaseBreakdown(List.of(), (t1 - t0) / 1e6, 0, 0);
        }

        long t2 = System.nanoTime();
        Map<String, Integer> dfMap = new HashMap<>();
        for (Bm25IndexMapper.TermDfRow row : bm25Mapper.listDocumentFrequencies(userId, queryTerms)) {
            dfMap.put(row.term(), row.df());
        }
        long t3 = System.nanoTime();

        long t4 = System.nanoTime();
        List<Bm25IndexMapper.PostingHit> postings = bm25Mapper.searchPostings(userId, queryTerms, List.of());
        long t5 = System.nanoTime();

        List<RagChunk> out = finishScoringAndMaterialize(
                postings, dfMap, stats.totalChunks(), stats.avgChunkLength(), queryTerms.size(), topK);
        return new PhaseBreakdown(out, (t1 - t0) / 1e6, (t3 - t2) / 1e6, (t5 - t4) / 1e6);
    }

    private List<RagChunk> finishScoringAndMaterialize(List<Bm25IndexMapper.PostingHit> postings,
                                                     Map<String, Integer> dfMap,
                                                     long totalChunks,
                                                     double avgLen,
                                                     int queryTermCount,
                                                     int topK) {
        if (postings == null || postings.isEmpty()) {
            return List.of();
        }
        List<Bm25Searcher.ScoredChunk> topScored = Bm25Searcher.scoreAndSelectTopK(
                postings, dfMap, totalChunks, avgLen, queryTermCount, topK);
        if (topScored.isEmpty()) {
            return List.of();
        }
        List<Long> topIds = topScored.stream().map(Bm25Searcher.ScoredChunk::chunkId).toList();
        Map<Long, Bm25IndexMapper.ChunkPayload> payloadMap = bm25Mapper.loadChunkPayloads(topIds).stream()
                .collect(Collectors.toMap(Bm25IndexMapper.ChunkPayload::chunkId, Function.identity()));

        List<RagChunk> out = new ArrayList<>(topScored.size());
        for (Bm25Searcher.ScoredChunk sc : topScored) {
            Bm25IndexMapper.ChunkPayload p = payloadMap.get(sc.chunkId());
            if (p != null) {
                out.add(RagChunk.builder()
                        .chunkId(sc.chunkId())
                        .documentId(p.documentId())
                        .documentTitle(p.documentTitle())
                        .content(p.content())
                        .chunkIndex(p.chunkIndex())
                        .keywordScore(sc.calibratedScore())
                        .build());
            }
        }
        return out;
    }

    private record PhaseBreakdown(List<RagChunk> chunks, double statsMs, double dfMs, double postingsMs) {}

    private String explainQuery(String sql) {
        return jdbcTemplate.queryForObject("EXPLAIN ANALYZE " + sql, String.class);
    }

    private static Stats summarize(List<Double> values) {
        List<Double> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        double sum = 0.0;
        for (double v : sorted) {
            sum += v;
        }
        double avg = sorted.isEmpty() ? 0.0 : sum / sorted.size();
        double p50 = percentile(sorted, 0.50);
        double p95 = percentile(sorted, 0.95);
        double max = sorted.isEmpty() ? 0.0 : sorted.get(sorted.size() - 1);
        return new Stats(avg, p50, p95, max);
    }

    private static double percentile(List<Double> sorted, double q) {
        if (sorted.isEmpty()) {
            return 0.0;
        }
        int idx = Math.min(sorted.size() - 1, Math.max(0, (int) Math.ceil(q * sorted.size()) - 1));
        return sorted.get(idx);
    }

    private record SeedSummary(long readyChunks, long totalPostingRows, long noisePostingRows) {}

    private record Stats(double avgMs, double p50Ms, double p95Ms, double maxMs) {}
}
