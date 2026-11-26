package cn.ray.runtime.infrastructure.adapter.port.knowledge;

import cn.ray.application.kb.model.DocumentChunkEntity;
import cn.ray.application.kb.model.DocumentEntity;
import cn.ray.application.kb.port.DocumentChunkRepository;
import cn.ray.application.kb.port.DocumentParserPort;
import cn.ray.application.kb.port.DocumentRepository;
import cn.ray.application.kb.port.EmbeddingPort;
import cn.ray.application.kb.service.DocumentIngestService;
import cn.ray.application.kb.service.chunk.TextChunker;
import cn.ray.runtime.infrastructure.adapter.repository.knowledge.Bm25IndexRepository;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BM25IndexBuilderTest {

    @Test
    void overwriteCapturesRemovedTermsBeforeDeletingChunksAndRefreshesStatsForBothOldAndNewTerms() {
        Bm25IndexRepository bm25Repo = mock(Bm25IndexRepository.class);
        @SuppressWarnings("unchecked")
        DocumentChunkRepository<DocumentChunkEntity> chunkRepo = mock(DocumentChunkRepository.class);
        @SuppressWarnings("unchecked")
        DocumentRepository<DocumentEntity> docRepo = mock(DocumentRepository.class);

        BM25IndexBuilder builder = new BM25IndexBuilder(bm25Repo, chunkRepo);
        TransactionTemplate tx = new TransactionTemplate(new AbstractPlatformTransactionManager() {
            @Override protected Object doGetTransaction() { return new Object(); }
            @Override protected void doBegin(Object transaction, TransactionDefinition definition) {}
            @Override protected void doCommit(DefaultTransactionStatus status) {}
            @Override protected void doRollback(DefaultTransactionStatus status) {}
        });
        DocumentIngestService ingest = new DocumentIngestService(
                mock(DocumentParserPort.class), mock(EmbeddingPort.class),
                docRepo, chunkRepo, new TextChunker(), tx, builder);

        DocumentEntity existingDoc = DocumentEntity.builder()
                .id(10L).userId(1L).title("旧笔记").fileName("note.md").tag("Java").status("READY").build();
        when(docRepo.findByIdForUpdate(10L)).thenReturn(Optional.of(existingDoc));

        // 模拟数据库真实约束：一旦 chunks.deleteByDocumentId(10L) 执行，findTermsByDocumentId(10L) 只能查到空列表
        var chunksDeleted = new java.util.concurrent.atomic.AtomicBoolean(false);
        when(bm25Repo.findUserIdByDocumentId(10L)).thenAnswer(inv -> chunksDeleted.get() ? null : 1L);
        when(bm25Repo.findTermsByDocumentId(10L)).thenAnswer(inv ->
                chunksDeleted.get() ? List.of() : List.of("legacyterm", "sharedterm"));
        when(chunkRepo.deleteByDocumentId(10L)).thenAnswer(inv -> {
            chunksDeleted.set(true);
            return 1;
        });

        DocumentChunkEntity newChunk = DocumentChunkEntity.builder()
                .id(201L).documentId(10L).userId(1L).chunkIndex(0).content("modernterm sharedterm").build();
        when(chunkRepo.findByDocumentId(10L)).thenReturn(List.of(newChunk));

        ingest.commitPrepared(existingDoc, new DocumentIngestService.PreparedDocument("modernterm sharedterm", List.of(newChunk)),
                "note.md", "Java");

        InOrder order = inOrder(bm25Repo, chunkRepo);
        order.verify(bm25Repo).findTermsByDocumentId(10L);
        order.verify(bm25Repo).deleteByDocumentId(10L);
        order.verify(bm25Repo).rebuildDocumentStats(eq(1L), argThat((Collection<String> terms) ->
                terms.contains("legacyterm") && terms.contains("sharedterm")));
        order.verify(chunkRepo).deleteByDocumentId(10L);
        order.verify(chunkRepo).saveAll(anyList());
        order.verify(bm25Repo).saveAll(anyList());
        order.verify(bm25Repo).rebuildDocumentStats(eq(1L), argThat((Collection<String> terms) ->
                terms.contains("modernterm") && terms.contains("sharedterm")));
    }

    @Test
    void deleteDocumentUpdatesRemovedTermsIncrementallyWithoutFullTableStatsWipe() {
        Bm25IndexRepository bm25Repo = mock(Bm25IndexRepository.class);
        @SuppressWarnings("unchecked")
        DocumentChunkRepository<DocumentChunkEntity> chunkRepo = mock(DocumentChunkRepository.class);
        BM25IndexBuilder builder = new BM25IndexBuilder(bm25Repo, chunkRepo);

        when(bm25Repo.findUserIdByDocumentId(10L)).thenReturn(1L);
        when(bm25Repo.findTermsByDocumentId(10L)).thenReturn(List.of("obsolete_term"), List.of());
        when(chunkRepo.findByDocumentId(10L)).thenReturn(List.of());

        builder.deleteByDocumentId(10L);
        assertEquals(0, builder.rebuild(10L, 1L));

        verify(bm25Repo).rebuildDocumentStats(eq(1L), eq(List.of("obsolete_term")));
        verify(bm25Repo, never()).rebuildDocumentStats(1L);
    }
}
