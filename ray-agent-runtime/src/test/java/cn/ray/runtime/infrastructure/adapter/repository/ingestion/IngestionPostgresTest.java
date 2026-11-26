package cn.ray.runtime.infrastructure.adapter.repository.ingestion;

import cn.ray.runtime.infrastructure.storage.file.LocalSourceFileStore;

import cn.ray.application.kb.service.DocumentIngestService;
import cn.ray.application.kb.ingestion.IngestionTask;
import cn.ray.application.kb.ingestion.IngestionService;
import cn.ray.application.kb.port.KeywordIndexPort;
import cn.ray.application.kb.port.EmbeddingPort;
import cn.ray.application.kb.port.DocumentParserPort;
import cn.ray.application.kb.service.chunk.TextChunker;
import cn.ray.runtime.infrastructure.adapter.port.knowledge.BM25SearchAdapter;
import cn.ray.runtime.infrastructure.adapter.repository.knowledge.Bm25IndexRepository;
import cn.ray.runtime.infrastructure.adapter.port.knowledge.BM25IndexBuilder;
import cn.ray.runtime.infrastructure.adapter.repository.document.DocumentRepositoryAdapter;
import cn.ray.runtime.infrastructure.adapter.repository.document.VectorStoreAdapter;
import cn.ray.runtime.infrastructure.adapter.port.knowledge.KnowledgeSearchAdapter;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 显式 -Drag.integration=true 才运行；仅使用本机数据库的随机隔离 schema，不接触项目数据。 */
@EnabledIfSystemProperty(named = "rag.integration", matches = "true")
class IngestionPostgresTest {
    @TempDir Path root;
    String schema;
    JdbcTemplate admin;
    JdbcTemplate jdbc;
    TransactionTemplate tx;
    DocumentRepositoryAdapter documents;
    VectorStoreAdapter chunks;
    JdbcIngestionTaskRepository tasks;
    LocalSourceFileStore files;
    BM25IndexBuilder index;
    EmbeddingPort embeddings;
    IngestionService service;

    @BeforeEach void setup() throws Exception {
        Path local = Path.of("../ray-agent-app/src/main/resources/application-local.yml");
        assumeTrue(Files.exists(local), "需要项目本机数据库配置");
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new FileSystemResource(local));
        Properties config = yaml.getObject();
        String url = config.getProperty("spring.datasource.url", "jdbc:postgresql://127.0.0.1:5432/ragdb");
        assumeTrue(url.matches("^jdbc:postgresql://(localhost|127\\.0\\.0\\.1)(:\\d+)?/.*"),
                "集成测试仅允许本机数据库");
        String password = System.getenv("PG_PASSWORD");
        if (password == null) password = config.getProperty("spring.datasource.password", "");
        assumeTrue(!password.startsWith("${"), "需要可用的本机数据库口令");
        DriverManagerDataSource base = new DriverManagerDataSource(url,
                config.getProperty("spring.datasource.username", "postgres"), password);
        admin = new JdbcTemplate(base);
        assumeTrue(Boolean.TRUE.equals(admin.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM pg_extension WHERE extname = 'vector')", Boolean.class)),
                "需要已安装 pgvector 的本机数据库");
        schema = "rag_test_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE SCHEMA " + schema);
        DriverManagerDataSource isolated = new DriverManagerDataSource(url,
                config.getProperty("spring.datasource.username", "postgres"), password);
        Properties properties = new Properties();
        properties.setProperty("currentSchema", schema + ",public");
        isolated.setConnectionProperties(properties);
        jdbc = new JdbcTemplate(isolated);
        tx = new TransactionTemplate(new DataSourceTransactionManager(isolated));
        String ddl = Files.readString(Path.of("../ray-agent-app/src/main/resources/schema.sql"));
        ddl = ddl.substring(0, ddl.indexOf("-- 系统用户表"));
        new ResourceDatabasePopulator(new ByteArrayResource(ddl.getBytes(StandardCharsets.UTF_8))).execute(isolated);
        documents = new DocumentRepositoryAdapter(jdbc);
        chunks = new VectorStoreAdapter(jdbc);
        tasks = new JdbcIngestionTaskRepository(jdbc);
        files = new LocalSourceFileStore(root.toString());
        index = new BM25IndexBuilder(new Bm25IndexRepository(jdbc), chunks);
        embeddings = mock(EmbeddingPort.class);
        when(embeddings.embedBatch(anyList())).thenAnswer(call -> {
            List<String> texts = call.getArgument(0);
            return texts.stream().map(text -> vector()).toList();
        });
        when(embeddings.embed(anyString())).thenReturn(vector());
        service = buildService(index, 3);
    }

    private IngestionService buildService(KeywordIndexPort keywordIndex, int attempts) {
        DocumentParserPort parser = (input, name) -> {
            try { return new String(input.readAllBytes(), StandardCharsets.UTF_8); }
            catch (IOException e) { throw new UncheckedIOException(e); }
        };
        var ingest = new DocumentIngestService(parser, embeddings, documents, chunks, new TextChunker(), tx, keywordIndex);
        return new IngestionService(ingest, documents, chunks, tasks, files, tx,
                attempts, Duration.ofMinutes(15), Duration.ZERO);
    }

    private static float[] vector() {
        float[] result = new float[1024]; result[0] = 1; return result;
    }

    private IngestionTask.Accepted submit(IngestionService target, String text, Long documentId) {
        return target.submit("Java.md", new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)),
                1L, "Java", documentId);
    }

    private void process(IngestionService target, IngestionTask.Accepted accepted) {
        target.process(new IngestionTask.Message(accepted.taskId(), accepted.documentVersion(), 1));
    }

    @AfterEach void cleanup() {
        if (schema != null) admin.execute("DROP SCHEMA " + schema + " CASCADE");
    }

    @Test void commitsBothIndexesAndIgnoresDuplicateDeliveryAndLatePublishCallbacks() {
        var accepted = submit(service, "Java 线程池处理任务，使用工作线程执行。", null);
        assertEquals(IngestionTask.Status.PENDING, tasks.find(accepted.taskId()).orElseThrow().status());
        process(service, accepted);
        process(service, accepted);
        tasks.published(accepted.taskId());
        tasks.publishFailed(accepted.taskId());
        assertEquals(IngestionTask.Status.SUCCEEDED, tasks.find(accepted.taskId()).orElseThrow().status());
        assertEquals("READY", documents.findById(accepted.documentId()).orElseThrow().getStatus());
        assertEquals(1, chunks.countByDocumentId(accepted.documentId()));
        verify(embeddings, times(1)).embedBatch(anyList());
        var keywords = new BM25SearchAdapter(new Bm25IndexRepository(jdbc));
        assertFalse(keywords.search("Java", 5, 1L, List.of("Java")).isEmpty());
        assertTrue(keywords.search("Java", 5, 2L, null).isEmpty());
        assertTrue(keywords.search("Java", 5, 1L, List.of("Other")).isEmpty());
        var semantic = new KnowledgeSearchAdapter(embeddings, chunks);
        assertFalse(semantic.search("线程池", 5, .45, 1L, List.of("Java")).isEmpty());
        assertTrue(semantic.search("线程池", 5, .45, 2L, null).isEmpty());
    }

    @Test void indexFailureRollsBackTheWholeReplacementAndPreservesOldContent() {
        var initial = submit(service, "Java 原来的可用内容", null);
        process(service, initial);
        Long originalChunk = chunks.findByDocumentId(initial.documentId()).get(0).getId();
        KeywordIndexPort broken = mock(KeywordIndexPort.class);
        when(broken.rebuild(anyLong(), anyLong())).thenThrow(new IllegalStateException("index down"));
        var failingService = buildService(broken, 1);
        var replacement = submit(failingService, "Java 新内容", initial.documentId());
        process(failingService, replacement);
        assertEquals(IngestionTask.Status.FAILED, tasks.find(replacement.taskId()).orElseThrow().status());
        assertEquals(originalChunk, chunks.findByDocumentId(initial.documentId()).get(0).getId());
        assertEquals("Java 原来的可用内容", documents.findById(initial.documentId()).orElseThrow().getFullText());
        assertEquals("READY", documents.findById(initial.documentId()).orElseThrow().getStatus());
    }

    @Test void leaseRecoveryFencesTheOldConsumerAndAllowsAnotherAttempt() {
        var accepted = submit(service, "Java 恢复任务", null);
        UUID oldToken = UUID.randomUUID();
        assertTrue(Boolean.TRUE.equals(tx.execute(status ->
                tasks.claim(accepted.taskId(), oldToken, Duration.ofMinutes(15), 3))));
        jdbc.update("UPDATE document_ingestion_task SET lease_until = now() - interval '1 second' WHERE id = ?",
                accepted.taskId());
        service.recoverExpired();
        assertEquals(IngestionTask.Status.PENDING, tasks.find(accepted.taskId()).orElseThrow().status());
        assertFalse(tasks.succeed(accepted.taskId(), oldToken));
        process(service, accepted);
        assertEquals(IngestionTask.Status.SUCCEEDED, tasks.find(accepted.taskId()).orElseThrow().status());
        assertEquals(2, tasks.find(accepted.taskId()).orElseThrow().attempts());
    }

    @Test void softDeletedDocumentCanBeRestoredAndReingestedInPostgres() {
        var accepted = submit(service, "Java 并发编程锁机制详解", null);
        process(service, accepted);
        Long docId = accepted.documentId();
        assertEquals(1, service.deleteDocument(docId, 1L));
        assertTrue(documents.findById(docId).isEmpty());
        assertTrue(documents.findByIdIncludingDeleted(docId).orElseThrow().getIsDeleted());

        assertTrue(service.restoreFromSourceIfAvailable(docId, 1L));
        assertFalse(documents.findById(docId).orElseThrow().getIsDeleted());
        var latestTask = tasks.latest(List.of(docId), 1L).get(0);
        assertEquals(IngestionTask.Status.PENDING, latestTask.status());
        service.process(new IngestionTask.Message(latestTask.id(), latestTask.documentVersion(), 1));
        assertEquals("READY", documents.findById(docId).orElseThrow().getStatus());
        assertEquals(1, chunks.countByDocumentId(docId));
    }
}
