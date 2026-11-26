package cn.ray.application.kb.service;

import cn.ray.application.kb.model.DocumentChunkEntity;
import cn.ray.application.kb.model.DocumentEntity;
import cn.ray.application.kb.port.DocumentChunkRepository;
import cn.ray.application.kb.port.DocumentRepository;
import cn.ray.application.kb.port.EmbeddingPort;
import cn.ray.application.kb.service.chunk.AdaptiveChunker;
import cn.ray.application.kb.service.chunk.TextChunker;
import cn.ray.domain.types.enums.DocumentStatus;
import cn.ray.domain.types.exception.BizException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * KnowledgeWriteService 单元测试
 */
class KnowledgeWriteServiceTest {

    private KnowledgeWriteService service;

    @Mock
    private DocumentIngestService documentIngestService;
    @Mock
    private DocumentRepository<DocumentEntity> documentRepository;
    @Mock
    private DocumentChunkRepository<DocumentChunkEntity> chunkRepository;
    @Mock
    private EmbeddingPort embeddingPort;
    @Mock
    private TextChunker textChunker;
    @Mock
    private cn.ray.application.kb.port.KeywordIndexPort keywordIndex;
    @Mock
    private cn.ray.application.kb.ingestion.IngestionTaskRepository ingestionTasks;

    private org.springframework.transaction.support.TransactionTemplate transactions;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        transactions = mock(org.springframework.transaction.support.TransactionTemplate.class);
        when(transactions.execute(any())).thenAnswer(call ->
                ((org.springframework.transaction.support.TransactionCallback<?>) call.getArgument(0))
                        .doInTransaction(new org.springframework.transaction.support.SimpleTransactionStatus()));
        when(documentRepository.findByIdForUpdate(anyLong())).thenAnswer(call ->
                documentRepository.findById(call.getArgument(0)));
        service = new KnowledgeWriteService(
                documentIngestService, documentRepository,
                chunkRepository, embeddingPort, textChunker, transactions,
                keywordIndex, ingestionTasks);
    }

    // ---------- writeNew ----------

    @Test
    void writeNew_blankContent_throws() {
        BizException ex = assertThrows(BizException.class,
                () -> service.writeNew(1L, "t", "tag", "  "));
        assertEquals(400, ex.getCode());
        verifyNoInteractions(documentIngestService);
    }

    @Test
    void writeNew_libraryFull_throwsAndBlocksNew() {
        when(documentRepository.countByUserIdAndStatusNot(1L, DocumentStatus.FAILED))
                .thenReturn(20L);

        BizException ex = assertThrows(BizException.class,
                () -> service.writeNew(1L, "t", "tag", "# content"));
        assertEquals(400, ex.getCode());
        assertTrue(ex.getMessage().contains("已满"));
        verifyNoInteractions(documentIngestService);
    }

    @Test
    void writeNew_underLimit_delegatesToIngest() {
        when(documentRepository.countByUserIdAndStatusNot(1L, DocumentStatus.FAILED))
                .thenReturn(19L);
        when(documentIngestService.ingest(anyString(), any(), eq(1L), eq("计网")))
                .thenReturn(new DocumentIngestService.IngestResult(55L, 3));

        KnowledgeWriteService.WriteResult r =
                service.writeNew(1L, "回写笔记", "计网", "# 新内容");

        assertEquals(55L, r.documentId());
        assertEquals(3, r.chunkCount());
        assertEquals("NEW", r.mode());
    }

    @Test
    void writeNew_blankTitle_usesTimestampName() {
        when(documentRepository.countByUserIdAndStatusNot(1L, DocumentStatus.FAILED))
                .thenReturn(0L);
        when(documentIngestService.ingest(anyString(), any(), eq(1L), isNull()))
                .thenReturn(new DocumentIngestService.IngestResult(1L, 1));

        service.writeNew(1L, "  ", null, "# x");

        verify(documentIngestService).ingest(
                argThat(name -> name.startsWith("回写-") && name.endsWith(".md")),
                any(), eq(1L), isNull());
    }

    // ---------- appendTo ----------

    @Test
    void appendTo_blankContent_throws() {
        assertThrows(BizException.class, () -> service.appendTo(1L, 10L, ""));
    }

    @Test
    void appendTo_docMissing_throws404() {
        when(documentRepository.findById(10L)).thenReturn(Optional.empty());

        BizException ex = assertThrows(BizException.class,
                () -> service.appendTo(1L, 10L, "# x"));
        assertEquals(404, ex.getCode());
    }

    @Test
    void appendTo_otherUsersDoc_throws403() {
        DocumentEntity doc = DocumentEntity.builder()
                .id(10L).userId(2L).isDeleted(false).build();
        when(documentRepository.findById(10L)).thenReturn(Optional.of(doc));

        BizException ex = assertThrows(BizException.class,
                () -> service.appendTo(1L, 10L, "# x"));
        assertEquals(403, ex.getCode());
    }

    @Test
    void appendTo_deletedDoc_throws() {
        DocumentEntity doc = DocumentEntity.builder()
                .id(10L).userId(1L).isDeleted(true).build();
        when(documentRepository.findById(10L)).thenReturn(Optional.of(doc));

        BizException ex = assertThrows(BizException.class,
                () -> service.appendTo(1L, 10L, "# x"));
        assertEquals(400, ex.getCode());
        assertTrue(ex.getMessage().contains("已删除"));
    }

    @Test
    void appendTo_continuesChunkIndexAndKeepsDocId() {
        DocumentEntity doc = DocumentEntity.builder()
                .id(10L).userId(1L).isDeleted(false).status("FAILED").build();
        when(documentRepository.findById(10L)).thenReturn(Optional.of(doc));

        DocumentChunkEntity c0 = DocumentChunkEntity.builder().chunkIndex(0).content("旧内容一").build();
        DocumentChunkEntity c1 = DocumentChunkEntity.builder().chunkIndex(1).content("旧内容二").build();
        when(chunkRepository.findByDocumentId(10L)).thenReturn(List.of(c0, c1));

        when(textChunker.chunk("追加内容")).thenReturn(List.of("chunk-a", "chunk-b"));
        when(embeddingPort.embedBatch(List.of("chunk-a", "chunk-b")))
                .thenReturn(List.of(new float[]{0.1f}, new float[]{0.2f}));
        when(documentRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        KnowledgeWriteService.WriteResult r = service.appendTo(1L, 10L, "追加内容");

        assertEquals(10L, r.documentId());
        assertEquals(2, r.chunkCount());
        assertEquals("APPEND", r.mode());
        assertEquals("READY", doc.getStatus());
        assertTrue(doc.getFullText().endsWith("追加内容"));
        verify(keywordIndex).rebuild(10L, 1L);
        verify(ingestionTasks).cancelForDocument(10L);
        verify(ingestionTasks).nextDocumentVersion(10L);

        verify(chunkRepository).saveAll(argThat(list -> {
            @SuppressWarnings("unchecked")
            List<DocumentChunkEntity> entities = (List<DocumentChunkEntity>) list;
            return entities.size() == 2
                    && entities.get(0).getChunkIndex() == 2
                    && entities.get(1).getChunkIndex() == 3
                    && entities.get(0).getDocumentId() == 10L;
        }));
    }

    @Test
    void appendTo_withAdaptiveChunkerInjectsBreadcrumbAndOffsets() {
        KnowledgeWriteService v2Service = new KnowledgeWriteService(
                documentIngestService, documentRepository, chunkRepository,
                embeddingPort, textChunker, new AdaptiveChunker(),
                transactions, keywordIndex, ingestionTasks);

        DocumentEntity doc = DocumentEntity.builder()
                .id(10L).userId(1L).fileName("note.md").fullText("# 第一章 旧内容\n已有正文。")
                .isDeleted(false).status("READY").build();
        when(documentRepository.findById(10L)).thenReturn(Optional.of(doc));
        when(chunkRepository.findByDocumentId(10L)).thenReturn(List.of(
                DocumentChunkEntity.builder().chunkIndex(0).content("已有正文。").build()
        ));
        when(embeddingPort.embedBatch(anyList())).thenAnswer(inv -> {
            List<String> texts = inv.getArgument(0);
            return texts.stream().map(t -> new float[]{0.5f}).toList();
        });

        String appendedMd = """
                # 第二章 追加章节
                章节总览。

                ## 2.1 核心结论
                这里是追加的子章节核心结论。
                """;
        KnowledgeWriteService.WriteResult res = v2Service.appendTo(1L, 10L, appendedMd);
        assertEquals(2, res.chunkCount());

        verify(chunkRepository).saveAll(argThat(list -> {
            @SuppressWarnings("unchecked")
            List<DocumentChunkEntity> entities = (List<DocumentChunkEntity>) list;
            DocumentChunkEntity sub = entities.get(1);
            return entities.size() == 2
                    && sub.getChunkIndex() == 2
                    && "section".equals(sub.getChunkType())
                    && sub.getContent().startsWith("【第二章 追加章节 > 2.1 核心结论】")
                    && sub.getMetadata() != null && sub.getMetadata().contains("第二章 追加章节 > 2.1 核心结论")
                    && sub.getStartOffset() != null && sub.getStartOffset() > 10;
        }));
    }

    @Test
    void appendTo_emptyChunks_throws() {
        DocumentEntity doc = DocumentEntity.builder()
                .id(10L).userId(1L).isDeleted(false).build();
        when(documentRepository.findById(10L)).thenReturn(Optional.of(doc));
        when(chunkRepository.findByDocumentId(10L)).thenReturn(List.of());
        when(textChunker.chunk(anyString())).thenReturn(List.of());

        BizException ex = assertThrows(BizException.class,
                () -> service.appendTo(1L, 10L, "x"));
        assertEquals(400, ex.getCode());
    }

    @Test
    void appendTo_runningIngestionIsRejectedBeforeAnyDataWrite() {
        var doc = DocumentEntity.builder().id(10L).userId(1L).isDeleted(false).status("READY").build();
        when(documentRepository.findById(10L)).thenReturn(Optional.of(doc));
        when(textChunker.chunk("新增")).thenReturn(List.of("新增"));
        when(embeddingPort.embedBatch(anyList())).thenReturn(List.of(new float[]{1}));
        var now = java.time.Instant.now();
        var task = new cn.ray.application.kb.ingestion.IngestionTask(java.util.UUID.randomUUID(), 10L, 1L,
                1, "key", "test.md", null,
                cn.ray.application.kb.ingestion.IngestionTask.Status.PROCESSING, 1, null, now, now);
        when(ingestionTasks.latest(List.of(10L), 1L)).thenReturn(List.of(task));
        BizException error = assertThrows(BizException.class, () -> service.appendTo(1L, 10L, "新增"));
        assertEquals(409, error.getCode());
        verify(chunkRepository, never()).saveAll(any());
        verifyNoInteractions(keywordIndex);
    }

    @Test
    void maxDocumentsLimit_isConfigurable() {
        service.setMaxDocumentsPerUser(2);
        when(documentRepository.countByUserIdAndStatusNot(1L, DocumentStatus.FAILED))
                .thenReturn(2L);

        assertThrows(BizException.class,
                () -> service.writeNew(1L, "t", "tag", "# x"));
    }
}
