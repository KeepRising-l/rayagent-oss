package cn.ray.agent.mapper;

import cn.ray.agent.entity.DocumentChunkEntity;
import cn.ray.agent.entity.IngestionTaskEntity;
import cn.ray.agent.model.RagChunk;
import cn.ray.agent.service.kb.rag.Bm25Searcher;
import cn.ray.agent.service.kb.rag.Bm25Tokenizer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 真实 PostgreSQL 16 + pgvector 集成测试。
 * <p>
 * 为什么需要它：其余测试跑在 H2 上，H2 把 vector 定义成 TEXT、不认识 {@code <=>} 余弦距离运算符，
 * 向量召回在 H2 上会报错后被 HybridRetriever 降级吞掉——用例虽然是绿的，但向量 SQL 从未被真正验证。
 * 这里用 Testcontainers 拉起与生产同款的 pgvector 镜像，并加载生产 schema.sql（vector(1024) + HNSW 索引）。
 * <p>
 * 本机没有 Docker 时整个类自动跳过（disabledWithoutDocker），只在自带 Docker 的 GitHub Actions 上执行。
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest
@ActiveProfiles("test")
class PgVectorIntegrationTest {

    private static final int DIM = 1024;

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres"));

    @DynamicPropertySource
    static void overrideProps(DynamicPropertyRegistry registry) {
        // 用生产同款建表脚本替换 H2 脚本，保证测的是真实的 vector(1024) 列和 HNSW 索引
        registry.add("spring.sql.init.schema-locations", () -> "classpath:schema.sql");
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        // 推迟后台 Outbox 调度器，防止它在测试期间抢走/锁住我们手工插入的任务
        registry.add("kb.ingestion.initial-delay-ms", () -> "3600000");
    }

    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private DocumentChunkMapper chunkMapper;
    @Autowired
    private IngestionTaskMapper taskMapper;
    @Autowired
    private Bm25Searcher bm25Searcher;
    @Autowired
    private TransactionTemplate transactionTemplate;

    @Test
    void vectorSearchRanksByCosineSimilarity() {
        long uid = 1001L;
        long otherUid = 1002L;
        long docId = insertReadyDocument(uid, "向量排序测试", 3, 3);
        long otherDocId = insertReadyDocument(otherUid, "其他用户文档", 1, 1);

        // 构造三个与查询向量 e0 夹角不同的单位向量：A 同向(相似度 1)、B 45°(约 0.707)、C 正交(0)
        long idA = insertChunk(docId, uid, "A", 0, unitVector(1.0, 0.0));
        long idB = insertChunk(docId, uid, "B", 1, unitVector(Math.sqrt(0.5), Math.sqrt(0.5)));
        long idC = insertChunk(docId, uid, "C", 2, unitVector(0.0, 1.0));
        insertChunk(otherDocId, otherUid, "别人的A", 0, unitVector(1.0, 0.0));

        String query = vectorLiteral(unitVector(1.0, 0.0));

        List<DocumentChunkEntity> all = chunkMapper.searchByVector(query, uid, 10, -1.0, null);
        assertEquals(List.of(idA, idB, idC), all.stream().map(DocumentChunkEntity::getId).toList(),
                "应按余弦距离从近到远排序，且不能召回其他用户的分块");
        assertEquals(1.0, all.get(0).getSimilarity(), 1e-4);
        assertEquals(Math.sqrt(0.5), all.get(1).getSimilarity(), 1e-4);
        assertEquals(0.0, all.get(2).getSimilarity(), 1e-4);

        List<DocumentChunkEntity> filtered = chunkMapper.searchByVector(query, uid, 10, 0.5, null);
        assertEquals(List.of(idA, idB), filtered.stream().map(DocumentChunkEntity::getId).toList(),
                "minScore=0.5 应过滤掉正交的 C");

        Integer hnsw = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM pg_indexes WHERE indexname = 'idx_chunk_embedding_hnsw'", Integer.class);
        assertEquals(1, hnsw, "生产 schema 中的 HNSW 向量索引应创建成功");
    }

    @Test
    void bm25SqlRunsOnRealPostgres() {
        long uid = 2001L;
        String hitText = "Outbox 本地消息表保证消息不丢失";
        String missText = "RRF 融合消除两路分数量纲差异";
        Map<String, Integer> hitTf = Bm25Tokenizer.termFrequencies(hitText);
        Map<String, Integer> missTf = Bm25Tokenizer.termFrequencies(missText);
        int hitLen = hitTf.values().stream().mapToInt(Integer::intValue).sum();
        int missLen = missTf.values().stream().mapToInt(Integer::intValue).sum();

        long docId = insertReadyDocument(uid, "BM25测试", 2, hitLen + missLen);
        long hitId = insertChunkWithTokens(docId, uid, hitText, 0, hitLen);
        long missId = insertChunkWithTokens(docId, uid, missText, 1, missLen);
        insertTerms(hitId, uid, hitTf);
        insertTerms(missId, uid, missTf);

        List<RagChunk> hits = bm25Searcher.search("本地消息表", 5, uid, null);
        assertFalse(hits.isEmpty(), "真实 PG 方言下 BM25 聚合 SQL 应能执行并命中");
        assertEquals(hitId, hits.get(0).getChunkId(), "包含查询词的分块应排第一");
    }

    @Test
    void skipLockedLetsTwoWorkersClaimDisjointTasks() throws Exception {
        long uid = 3001L;
        long docId = insertReadyDocument(uid, "Outbox抢占测试", 0, 0);
        for (int v = 1; v <= 4; v++) {
            jdbcTemplate.update("""
                    INSERT INTO document_ingestion_task
                        (id, document_id, user_id, document_version, storage_key, file_name, status, next_attempt_at, created_at)
                    VALUES (?, ?, ?, ?, 'k', 'f.txt', 'PENDING', now() - interval '1 hour', now() - (? * interval '1 second'))
                    """, UUID.randomUUID(), docId, uid, v, 10 - v);
        }
        LocalDateTime now = LocalDateTime.now().plusHours(1);
        LocalDateTime republishBefore = now.minusHours(2);

        CountDownLatch workerALocked = new CountDownLatch(1);
        CountDownLatch releaseWorkerA = new CountDownLatch(1);
        AtomicReference<Throwable> workerAError = new AtomicReference<>();

        // 实例 A：开事务锁住 2 行后先不提交，模拟"正在投递中"
        CompletableFuture<Set<String>> workerA = CompletableFuture.supplyAsync(() -> {
            try {
                return transactionTemplate.execute(status -> {
                    Set<String> ids = taskMapper.findPublishableTasks(now, republishBefore, 2).stream()
                            .map(IngestionTaskEntity::getId).collect(Collectors.toSet());
                    workerALocked.countDown();
                    try {
                        releaseWorkerA.await(30, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return ids;
                });
            } catch (Throwable t) {
                workerAError.set(t);
                workerALocked.countDown();
                throw t;
            }
        });

        assertTrue(workerALocked.await(30, TimeUnit.SECONDS), "实例 A 应在超时前完成加锁");
        if (workerAError.get() != null) {
            fail("实例 A 执行 findPublishableTasks 抛异常", workerAError.get());
        }

        // 实例 B：同时抢，SKIP LOCKED 应直接跳过 A 锁住的行，不阻塞、不重复
        Set<String> idsB = transactionTemplate.execute(status ->
                taskMapper.findPublishableTasks(now, republishBefore, 2).stream()
                        .map(IngestionTaskEntity::getId).collect(Collectors.toSet()));

        releaseWorkerA.countDown();
        Set<String> idsA = workerA.get(30, TimeUnit.SECONDS);

        assertEquals(2, idsA.size());
        assertEquals(2, idsB.size(), "实例 B 不应被 A 的行锁阻塞，而是拿到剩下的 2 条");
        Set<String> intersection = new HashSet<>(idsA);
        intersection.retainAll(idsB);
        assertTrue(intersection.isEmpty(), "两个实例抢到的任务不能有交集：A=" + idsA + " B=" + idsB);
    }

    // ---------- 测试数据工具方法 ----------

    private long insertReadyDocument(long uid, String title, int chunkCount, long totalTokens) {
        return jdbcTemplate.queryForObject("""
                INSERT INTO document (user_id, title, status, chunk_count, total_tokens)
                VALUES (?, ?, 'READY', ?, ?) RETURNING id
                """, Long.class, uid, title, chunkCount, totalTokens);
    }

    private long insertChunk(long docId, long uid, String content, int index, double[] vec) {
        return jdbcTemplate.queryForObject("""
                INSERT INTO document_chunk (document_id, user_id, content, embedding, chunk_index, token_count)
                VALUES (?, ?, ?, CAST(? AS vector), ?, 1) RETURNING id
                """, Long.class, docId, uid, content, vectorLiteral(vec), index);
    }

    private long insertChunkWithTokens(long docId, long uid, String content, int index, int tokenCount) {
        return jdbcTemplate.queryForObject("""
                INSERT INTO document_chunk (document_id, user_id, content, chunk_index, token_count)
                VALUES (?, ?, ?, ?, ?) RETURNING id
                """, Long.class, docId, uid, content, index, tokenCount);
    }

    private void insertTerms(long chunkId, long uid, Map<String, Integer> tf) {
        tf.forEach((term, count) -> jdbcTemplate.update(
                "INSERT INTO bm25_index (chunk_id, user_id, term, tf) VALUES (?, ?, ?, ?)",
                chunkId, uid, term, count));
    }

    /** 只在前两维有值的 1024 维向量 */
    private static double[] unitVector(double x0, double x1) {
        double[] v = new double[DIM];
        v[0] = x0;
        v[1] = x1;
        return v;
    }

    private static String vectorLiteral(double[] v) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < v.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(v[i]);
        }
        return sb.append(']').toString();
    }
}
