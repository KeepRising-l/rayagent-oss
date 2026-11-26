package cn.ray.application.kb.service;

import cn.ray.application.kb.model.DocumentChunkEntity;
import cn.ray.application.kb.model.DocumentEntity;
import cn.ray.application.kb.port.DocumentChunkRepository;
import cn.ray.application.kb.port.DocumentParserPort;
import cn.ray.application.kb.port.DocumentRepository;
import cn.ray.application.kb.port.EmbeddingPort;
import cn.ray.application.kb.service.chunk.TextChunker;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DocumentIngestServiceTest {

    @SuppressWarnings("unchecked")
    @Test
    void commitPreparedPreservesCustomTitleOnOverwriteAndUpdatesDefaultTitle() {
        DocumentParserPort parser = mock(DocumentParserPort.class);
        EmbeddingPort embeddings = mock(EmbeddingPort.class);
        DocumentRepository<DocumentEntity> documents = mock(DocumentRepository.class);
        DocumentChunkRepository<DocumentChunkEntity> chunks = mock(DocumentChunkRepository.class);
        TextChunker chunker = mock(TextChunker.class);
        TransactionTemplate transactions = mock(TransactionTemplate.class);
        when(transactions.execute(any())).thenAnswer(inv ->
                ((TransactionCallback<?>) inv.getArgument(0)).doInTransaction(new SimpleTransactionStatus()));
        when(parser.parse(any(), anyString())).thenReturn("更新后的全文");
        when(chunker.chunk(anyString())).thenReturn(List.of("更新后的全文"));
        when(embeddings.embedBatch(anyList())).thenReturn(List.of(new float[]{0.1f, 0.2f}));

        // 1. 用户自定义标题：覆盖上传新文件名时保留原自定义标题
        DocumentEntity customTitled = DocumentEntity.builder()
                .id(10L).userId(7L).fileName("old.md").title("我的自定义笔记").tag("Java")
                .build();
        when(documents.findByIdForUpdate(10L)).thenReturn(Optional.of(customTitled));

        DocumentIngestService service = new DocumentIngestService(
                parser, embeddings, documents, chunks, chunker, transactions);
        service.completeOverwrite(customTitled,
                new ByteArrayInputStream("x".getBytes(StandardCharsets.UTF_8)),
                "new-upload.md", "Java");

        assertEquals("我的自定义笔记", customTitled.getTitle());
        assertEquals("new-upload.md", customTitled.getFileName());

        // 2. 未改过名的默认标题：随新文件名同步更新
        DocumentEntity defaultTitled = DocumentEntity.builder()
                .id(11L).userId(7L).fileName("old.md").title("old").tag("old")
                .build();
        when(documents.findByIdForUpdate(11L)).thenReturn(Optional.of(defaultTitled));
        service.completeOverwrite(defaultTitled,
                new ByteArrayInputStream("x".getBytes(StandardCharsets.UTF_8)),
                "fresh-name.md", "Java");

        assertEquals("fresh-name", defaultTitled.getTitle());
    }
}
