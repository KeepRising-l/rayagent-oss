package cn.ray.application.kb.ingestion;

import cn.ray.application.kb.service.DocumentIngestService;
import cn.ray.application.kb.model.DocumentEntity;
import cn.ray.application.kb.model.DocumentChunkEntity;
import cn.ray.application.kb.port.DocumentRepository;
import cn.ray.application.kb.port.DocumentChunkRepository;
import cn.ray.domain.types.exception.BizException;
import org.junit.jupiter.api.*;
import org.springframework.transaction.*;
import org.springframework.transaction.support.*;

import java.io.*;
import java.time.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class IngestionServiceTest {
    final DocumentIngestService ingest = mock(DocumentIngestService.class);
    final DocumentRepository<DocumentEntity> documents = mock(DocumentRepository.class);
    final DocumentChunkRepository<DocumentChunkEntity> chunks = mock(DocumentChunkRepository.class);
    final IngestionTaskRepository tasks = mock(IngestionTaskRepository.class);
    final SourceFileStore files = mock(SourceFileStore.class);
    final DocumentEntity document = DocumentEntity.builder().id(10L).userId(1L).status("PENDING").build();
    final IngestionTask task = new IngestionTask(UUID.randomUUID(), 10L, 1L, 2, "source-key", "test.md",
            "Java", IngestionTask.Status.PENDING, 0, null, Instant.now(), Instant.now());
    IngestionService service;

    @BeforeEach void setup() {
        TransactionTemplate tx = new TransactionTemplate(new AbstractPlatformTransactionManager() {
            protected Object doGetTransaction() { return new Object(); }
            protected void doBegin(Object t, TransactionDefinition d) {}
            protected void doCommit(DefaultTransactionStatus s) {}
            protected void doRollback(DefaultTransactionStatus s) {}
        });
        service = new IngestionService(ingest, documents, chunks, tasks, files, tx,
                3, Duration.ofMinutes(15), Duration.ofSeconds(30));
        when(tasks.find(task.id())).thenReturn(Optional.of(task));
        when(documents.findByIdForUpdate(10L)).thenReturn(Optional.of(document));
        when(tasks.isCurrentVersion(task)).thenReturn(true);
        when(tasks.claim(eq(task.id()), any(), any(), eq(3))).thenReturn(true);
        when(tasks.ownsLease(eq(task.id()), any())).thenReturn(true);
        when(tasks.succeed(eq(task.id()), any())).thenReturn(true);
        when(files.open(task.storageKey())).thenReturn(new ByteArrayInputStream(new byte[]{1}));
    }

    IngestionTask.Message message() { return new IngestionTask.Message(task.id(), 2, 1); }

    @Test void sourceIsStoredBeforeTheDocumentAndTaskTransaction() {
        when(files.save(any())).thenAnswer(i -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            return "source-key";
        });
        when(ingest.beginIngest("test.md", 1L, "Java")).thenReturn(document);
        when(tasks.nextDocumentVersion(10L)).thenReturn(2L);
        doAnswer(i -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            IngestionTask inserted = i.getArgument(0);
            assertEquals(1L, inserted.userId());
            assertEquals(2, inserted.documentVersion());
            assertEquals("source-key", inserted.storageKey());
            return null;
        }).when(tasks).insert(any());
        var accepted = service.submit("test.md", new ByteArrayInputStream(new byte[]{1}), 1L, "Java", null);
        assertNotNull(accepted.taskId());
        assertEquals(10L, accepted.documentId());
        assertEquals("PENDING", document.getStatus());
    }

    @Test void preparationIsOutsideTransactionAndSuccessIsInsideTheCommitTransaction() {
        var prepared = new DocumentIngestService.PreparedDocument("text", List.of());
        when(ingest.prepare(eq(10L), eq(1L), any(), eq("test.md"))).thenAnswer(i -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            return prepared;
        });
        when(ingest.commitPrepared(document, prepared, "test.md", "Java")).thenAnswer(i -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            return new DocumentIngestService.IngestResult(10L, 1);
        });
        doAnswer(i -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            return true;
        }).when(tasks).succeed(eq(task.id()), any());
        service.process(message());
        var order = inOrder(ingest, tasks);
        order.verify(ingest).commitPrepared(document, prepared, "test.md", "Java");
        order.verify(tasks).succeed(eq(task.id()), any());
    }

    @Test void duplicateDeliveryDoesNotReadFilesOrCallEmbedding() {
        when(tasks.claim(eq(task.id()), any(), any(), eq(3))).thenReturn(false);
        service.process(message());
        verify(files, never()).open(any());
        verifyNoInteractions(ingest);
    }

    @Test void anOldDocumentVersionIsCancelledBeforeClaim() {
        when(tasks.isCurrentVersion(task)).thenReturn(false);
        service.process(message());
        verify(tasks).cancel(task.id());
        verify(tasks, never()).claim(any(), any(), any(), anyInt());
        verify(files, never()).open(any());
    }

    @Test void anExpiredExecutionCannotCommitLateResults() {
        when(ingest.prepare(anyLong(), anyLong(), any(), anyString()))
                .thenReturn(new DocumentIngestService.PreparedDocument("text", List.of()));
        when(tasks.ownsLease(eq(task.id()), any())).thenReturn(false);
        service.process(message());
        verify(ingest, never()).commitPrepared(any(), any(), any(), any());
        verify(tasks, never()).succeed(any(), any());
    }

    @Test void overwriteFailureKeepsOldReadyContentAndPersistsTheTaskFailure() {
        document.setStatus("READY");
        when(chunks.countByDocumentId(10L)).thenReturn(3L);
        when(ingest.prepare(anyLong(), anyLong(), any(), anyString())).thenThrow(new IllegalStateException());
        when(tasks.fail(eq(task.id()), any(), eq(3), any(), anyString()))
                .thenReturn(Optional.of(IngestionTask.Status.FAILED));
        service.process(message());
        assertEquals("READY", document.getStatus());
        assertNotNull(document.getProcessingFinishedAt());
        verify(ingest, never()).commitPrepared(any(), any(), any(), any());
    }

    @Test void aSupersededExecutionCannotMarkTheNewVersionFailed() {
        when(tasks.isCurrentVersion(task)).thenReturn(true, false);
        when(ingest.prepare(anyLong(), anyLong(), any(), anyString())).thenThrow(new IllegalStateException());
        service.process(message());
        verify(tasks).cancel(task.id());
        verify(tasks, never()).fail(any(), any(), anyInt(), any(), any());
    }

    @Test void otherUsersCannotReadOrRetryTaskMetadata() {
        assertThrows(BizException.class, () -> service.get(task.id(), 99L));
        assertThrows(BizException.class, () -> service.retry(task.id(), 99L));
        verify(tasks, never()).retry(any());
    }

    @Test void nonRetryableEmbeddingAuthFailureMarksTaskFailedImmediatelyWithSpecificReason() {
        when(ingest.prepare(anyLong(), anyLong(), any(), anyString()))
                .thenThrow(new IllegalStateException("Embedding API 返回 401: {\"code\":30014,\"message\":\"Token is invalid.\"}"));
        when(tasks.fail(eq(task.id()), any(), eq(1), any(), contains("向量服务密钥无效")))
                .thenReturn(Optional.of(IngestionTask.Status.FAILED));
        service.process(message());
        assertEquals("FAILED", document.getStatus());
        assertTrue(document.getErrorMessage().contains("向量服务密钥无效"));
    }

    @Test void restoreFromSourceIfAvailableRebuildsDocumentWhenPersistedSourceExists() {
        document.setIsDeleted(true);
        document.setFileName("resume.pdf");
        document.setTag("简历");
        when(documents.findByIdForUpdate(10L)).thenReturn(Optional.empty());
        when(documents.findByIdForUpdateIncludingDeleted(10L)).thenReturn(Optional.of(document));
        when(tasks.latest(List.of(10L), 1L)).thenReturn(List.of(task));
        when(tasks.nextDocumentVersion(10L)).thenReturn(3L);

        boolean restored = service.restoreFromSourceIfAvailable(10L, 1L);

        assertTrue(restored);
        assertFalse(Boolean.TRUE.equals(document.getIsDeleted()));
        assertEquals("PENDING", document.getStatus());
        verify(documents).restoreById(10L);
        verify(tasks).insert(argThat(inserted ->
                inserted.documentId().equals(10L)
                        && inserted.documentVersion() == 3
                        && "source-key".equals(inserted.storageKey())
                        && inserted.status() == IngestionTask.Status.PENDING));
    }

    @Test void restoreFromSourceIfAvailableFallsBackToDocumentFullTextWhenSourceMissing() {
        document.setIsDeleted(true);
        document.setTitle("写回笔记");
        document.setFileName("写回笔记.md");
        document.setTag("Java");
        document.setFullText("# 标题\n\n这是写回知识库的正文内容");
        when(documents.findById(10L)).thenReturn(Optional.empty());
        when(documents.findByIdIncludingDeleted(10L)).thenReturn(Optional.of(document));
        when(documents.findByIdForUpdate(10L)).thenReturn(Optional.empty());
        when(documents.findByIdForUpdateIncludingDeleted(10L)).thenReturn(Optional.of(document));
        when(tasks.latest(List.of(10L), 1L)).thenReturn(List.of());
        when(files.save(any())).thenReturn("fallback-key");
        when(tasks.nextDocumentVersion(10L)).thenReturn(1L);

        boolean restored = service.restoreFromSourceIfAvailable(10L, 1L);

        assertTrue(restored);
        assertFalse(Boolean.TRUE.equals(document.getIsDeleted()));
        assertEquals("PENDING", document.getStatus());
        verify(files).save(any());
        verify(tasks).insert(argThat(inserted ->
                inserted.documentId().equals(10L)
                        && "fallback-key".equals(inserted.storageKey())
                        && "写回笔记.md".equals(inserted.fileName())
                        && inserted.status() == IngestionTask.Status.PENDING));
    }

    @Test void successfulCommitCleansUpObsoleteStorageKeysOfOlderVersions() {
        var prepared = new DocumentIngestService.PreparedDocument("text", List.of());
        when(ingest.prepare(eq(10L), eq(1L), any(), eq("test.md"))).thenReturn(prepared);
        when(ingest.commitPrepared(document, prepared, "test.md", "Java"))
                .thenReturn(new DocumentIngestService.IngestResult(10L, 1));
        when(tasks.obsoleteStorageKeys(10L, "source-key")).thenReturn(List.of("old-key-1", "old-key-2"));

        service.process(message());

        verify(files).delete("old-key-1");
        verify(files).delete("old-key-2");
        verify(files, never()).delete("source-key");
    }

    @Test void heartbeatIsolatesSingleTaskTransientFailureAndContinuesRenewingOtherActiveTasks() throws Exception {
        IngestionTask secondTask = new IngestionTask(UUID.randomUUID(), 20L, 1L, 1, "source-key-2", "second.pdf",
                "Java", IngestionTask.Status.PENDING, 0, null, Instant.now(), Instant.now());
        DocumentEntity secondDoc = DocumentEntity.builder().id(20L).userId(1L).status("PENDING").build();
        when(tasks.find(secondTask.id())).thenReturn(Optional.of(secondTask));
        when(documents.findByIdForUpdate(20L)).thenReturn(Optional.of(secondDoc));
        when(tasks.isCurrentVersion(secondTask)).thenReturn(true);
        when(tasks.claim(eq(secondTask.id()), any(), any(), eq(3))).thenReturn(true);
        when(tasks.ownsLease(eq(secondTask.id()), any())).thenReturn(true);
        when(tasks.succeed(eq(secondTask.id()), any())).thenReturn(true);
        when(files.open("source-key-2")).thenReturn(new ByteArrayInputStream(new byte[]{2}));

        var bothEntered = new java.util.concurrent.CountDownLatch(2);
        var releasePrepare = new java.util.concurrent.CountDownLatch(1);
        when(ingest.prepare(anyLong(), eq(1L), any(), anyString())).thenAnswer(inv -> {
            bothEntered.countDown();
            releasePrepare.await(3, java.util.concurrent.TimeUnit.SECONDS);
            return new DocumentIngestService.PreparedDocument("text", List.of());
        });
        when(ingest.commitPrepared(any(), any(), anyString(), anyString()))
                .thenReturn(new DocumentIngestService.IngestResult(10L, 1));

        // 第一个任务续租抛临时 JDBC 异常，第二个任务续租正常返回 true
        when(tasks.renew(eq(task.id()), any(), any()))
                .thenThrow(new IllegalStateException("transient db timeout"))
                .thenReturn(true);
        when(tasks.renew(eq(secondTask.id()), any(), any())).thenReturn(true);

        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var f1 = pool.submit(() -> service.process(message()));
            var f2 = pool.submit(() -> service.process(new IngestionTask.Message(secondTask.id(), 1, 1)));
            assertTrue(bothEntered.await(2, java.util.concurrent.TimeUnit.SECONDS));

            // 第一次心跳：task 1 异常不应中断 secondTask 续租，也不应把 task 1 从 active 误移除
            assertDoesNotThrow(() -> service.heartbeat());
            verify(tasks, times(1)).renew(eq(secondTask.id()), any(), any());

            // 第二次心跳：task 1 恢复正常并成功续租
            service.heartbeat();
            verify(tasks, times(2)).renew(eq(task.id()), any(), any());
            verify(tasks, times(2)).renew(eq(secondTask.id()), any(), any());

            releasePrepare.countDown();
            f1.get(2, java.util.concurrent.TimeUnit.SECONDS);
            f2.get(2, java.util.concurrent.TimeUnit.SECONDS);
        } finally {
            releasePrepare.countDown();
            pool.shutdownNow();
        }
    }
}
