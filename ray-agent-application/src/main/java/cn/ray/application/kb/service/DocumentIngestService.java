package cn.ray.application.kb.service;

import cn.ray.application.kb.model.DocumentChunkEntity;
import cn.ray.application.kb.model.DocumentEntity;
import cn.ray.application.kb.port.KeywordIndexPort;
import cn.ray.application.kb.port.EmbeddingPort;
import cn.ray.application.kb.port.DocumentRepository;
import cn.ray.application.kb.port.DocumentParserPort;
import cn.ray.application.kb.port.DocumentChunkRepository;
import cn.ray.application.kb.service.chunk.AdaptiveChunker;
import cn.ray.application.kb.service.chunk.TextChunker;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.InputStream;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/** 文档处理：耗时准备在事务外；自适应分块（带章节面包屑）、BM25 索引和 READY 状态在同一短事务提交。 */
public class DocumentIngestService {
    private final DocumentParserPort parser;
    private final EmbeddingPort embeddings;
    private final DocumentRepository<DocumentEntity> documents;
    private final DocumentChunkRepository<DocumentChunkEntity> chunks;
    private final TextChunker chunker;
    private final AdaptiveChunker adaptiveChunker;
    private final TransactionTemplate transactions;
    private final KeywordIndexPort keywordIndex;

    public DocumentIngestService(DocumentParserPort parser, EmbeddingPort embeddings,
                                 DocumentRepository<DocumentEntity> documents,
                                 DocumentChunkRepository<DocumentChunkEntity> chunks,
                                 TextChunker chunker, TransactionTemplate transactions) {
        this(parser, embeddings, documents, chunks, chunker, new AdaptiveChunker(), transactions, null);
    }

    public DocumentIngestService(DocumentParserPort parser, EmbeddingPort embeddings,
                                 DocumentRepository<DocumentEntity> documents,
                                 DocumentChunkRepository<DocumentChunkEntity> chunks,
                                 TextChunker chunker, TransactionTemplate transactions,
                                 KeywordIndexPort keywordIndex) {
        this(parser, embeddings, documents, chunks, chunker, new AdaptiveChunker(), transactions, keywordIndex);
    }

    public DocumentIngestService(DocumentParserPort parser, EmbeddingPort embeddings,
                                 DocumentRepository<DocumentEntity> documents,
                                 DocumentChunkRepository<DocumentChunkEntity> chunks,
                                 TextChunker chunker, AdaptiveChunker adaptiveChunker,
                                 TransactionTemplate transactions,
                                 KeywordIndexPort keywordIndex) {
        this.parser = parser;
        this.embeddings = embeddings;
        this.documents = documents;
        this.chunks = chunks;
        this.chunker = chunker;
        this.adaptiveChunker = adaptiveChunker;
        this.transactions = transactions;
        this.keywordIndex = keywordIndex;
    }

    /** 此方法不修改数据库，可在 MQ 消费者领取任务后调用。 */
    public PreparedDocument prepare(Long documentId, Long userId, InputStream input, String fileName) {
        String text = parser.parse(input, fileName);
        if (text == null || text.isBlank()) throw new IllegalStateException("文档解析结果为空");

        List<AdaptiveChunker.Chunk> structured = adaptiveChunker != null
                ? adaptiveChunker.chunk(text, fileName)
                : List.of();
        if (structured.isEmpty()) {
            List<String> fallbackPieces = chunker.chunk(text);
            structured = new ArrayList<>(fallbackPieces.size());
            for (String piece : fallbackPieces) {
                structured.add(new AdaptiveChunker.Chunk(piece, 0, piece.length(), "paragraph", null));
            }
        }
        if (structured.isEmpty()) throw new IllegalStateException("文档解析结果为空");

        List<String> textsToEmbed = structured.stream()
                .map(DocumentIngestService::enrichWithBreadcrumb)
                .toList();
        List<float[]> vectors = embeddings.embedBatch(textsToEmbed);
        if (vectors == null || vectors.size() != structured.size()) {
            throw new IllegalStateException("向量数量与分块数量不一致");
        }
        List<DocumentChunkEntity> entities = new ArrayList<>(structured.size());
        for (int i = 0; i < structured.size(); i++) {
            if (vectors.get(i) == null || vectors.get(i).length == 0) {
                throw new IllegalStateException("向量服务返回空向量");
            }
            AdaptiveChunker.Chunk c = structured.get(i);
            entities.add(DocumentChunkEntity.builder()
                    .documentId(documentId)
                    .userId(userId)
                    .content(textsToEmbed.get(i))
                    .embedding(vectors.get(i))
                    .chunkIndex(i)
                    .startOffset(c.startOffset())
                    .endOffset(c.endOffset())
                    .chunkType(c.chunkType())
                    .metadata(c.metadata() == null ? null : AdaptiveChunker.toJson(c.metadata()))
                    .build());
        }
        return new PreparedDocument(text, List.copyOf(entities));
    }

    /**
     * 为带章节面包屑的 Markdown 分块注入层级上下文前缀，避免子章节脱离父标题后语义与关键词召回退化。
     */
    static String enrichWithBreadcrumb(AdaptiveChunker.Chunk chunk) {
        if (chunk.metadata() != null) {
            Object section = chunk.metadata().get("section");
            if (section != null && !section.toString().isBlank() && !"导言".equals(section.toString())) {
                String prefix = "【" + section + "】\n";
                if (!chunk.content().startsWith(prefix)) {
                    return prefix + chunk.content();
                }
            }
        }
        return chunk.content();
    }

    /** 调用方可把此提交和任务 SUCCEEDED 更新放在同一事务中。 */
    public IngestResult commitPrepared(DocumentEntity document, PreparedDocument prepared,
                                       String fileName, String tag) {
        return transactions.execute(tx -> {
            DocumentEntity current = documents.findByIdForUpdate(document.getId())
                    .orElseThrow(() -> new IllegalStateException("文档已删除"));
            if (!current.getUserId().equals(document.getUserId())) {
                throw new IllegalStateException("文档归属不一致");
            }
            if (keywordIndex != null) keywordIndex.deleteByDocumentId(current.getId());
            chunks.deleteByDocumentId(current.getId());
            chunks.saveAll(prepared.chunks());
            // 索引失败则整个事务回滚，不会提交缺少索引的 READY 文档。
            if (keywordIndex != null) keywordIndex.rebuild(current.getId(), current.getUserId());
            String previousTitle = current.getTitle();
            String previousFileName = current.getFileName();
            current.setFullText(prepared.fullText());
            current.setWordCount(prepared.fullText().length());
            current.setCharCount(prepared.fullText().length());
            current.setDocType(AdaptiveChunker.detectType(prepared.fullText(), fileName).name());
            current.setFileName(fileName);
            boolean hasCustomTitle = previousTitle != null && !previousTitle.isBlank()
                    && !previousTitle.trim().equals(defaultTagFromFileName(previousFileName));
            if (!hasCustomTitle) {
                current.setTitle(defaultTagFromFileName(fileName));
            }
            if (tag != null && !tag.isBlank()) current.setTag(tag.trim());
            current.setStatus("READY");
            current.setProcessingFinishedAt(LocalDateTime.now());
            current.setErrorMessage(null);
            documents.save(current);
            return new IngestResult(current.getId(), prepared.chunks().size());
        });
    }

    public DocumentEntity beginIngest(String fileName, Long userId, String tag) {
        String defaultTag = defaultTagFromFileName(fileName);
        if (defaultTag.length() > 50) defaultTag = defaultTag.substring(0, 50);
        return documents.save(DocumentEntity.builder().userId(userId)
                .title(defaultTagFromFileName(fileName)).fileName(fileName)
                .tag(tag == null || tag.isBlank() ? defaultTag : tag.trim())
                .status("PARSING").processingStartedAt(LocalDateTime.now()).build());
    }

    public DocumentEntity beginOverwrite(Long documentId, String fileName, String tag) {
        DocumentEntity document = documents.findById(documentId)
                .orElseThrow(() -> new IllegalStateException("文档不存在"));
        document.setProcessingStartedAt(LocalDateTime.now());
        document.setProcessingFinishedAt(null);
        document.setErrorMessage(null);
        documents.save(document);
        return document;
    }

    public IngestResult ingest(String fileName, InputStream input, Long userId, String tag) {
        return completeIngest(beginIngest(fileName, userId, tag), input, fileName);
    }

    public IngestResult completeIngest(DocumentEntity document, InputStream input, String fileName) {
        return completeOverwrite(document, input, fileName, document.getTag());
    }

    public IngestResult completeOverwrite(DocumentEntity document, InputStream input,
                                           String fileName, String tag) {
        try {
            return commitPrepared(document, prepare(document.getId(), document.getUserId(), input, fileName),
                    fileName, tag);
        } catch (Exception e) {
            markFailed(document, "文档处理失败，请检查文件和 Embedding 配置");
            throw new IllegalStateException("文档入库失败（已有可用内容保持不变）", e);
        }
    }

    public int deleteDocument(Long documentId) {
        Integer count = transactions.execute(tx -> {
            DocumentEntity document = documents.findByIdForUpdate(documentId)
                    .orElseThrow(() -> new IllegalStateException("文档不存在"));
            if (keywordIndex != null) keywordIndex.deleteByDocumentId(documentId);
            int removed = chunks.deleteByDocumentId(documentId);
            documents.deleteById(documentId);
            if (keywordIndex != null) keywordIndex.rebuild(documentId, document.getUserId());
            return removed;
        });
        return count == null ? 0 : count;
    }

    public void markSubmissionRejected(DocumentEntity document, boolean overwrite) {
        markFailed(document, "当前处理任务较多，请稍后重试");
    }

    private void markFailed(DocumentEntity document, String message) {
        transactions.executeWithoutResult(tx -> documents.findByIdForUpdate(document.getId()).ifPresent(current -> {
            current.setStatus(chunks.countByDocumentId(current.getId()) > 0 ? "READY" : "FAILED");
            current.setProcessingFinishedAt(LocalDateTime.now());
            current.setErrorMessage(message);
            documents.save(current);
        }));
    }

    private static String defaultTagFromFileName(String fileName) {
        if (fileName == null || fileName.isBlank()) return "未命名";
        int dot = fileName.lastIndexOf('.');
        return (dot > 0 ? fileName.substring(0, dot) : fileName).trim();
    }

    public record PreparedDocument(String fullText, List<DocumentChunkEntity> chunks) {}
    public record IngestResult(Long documentId, int chunkCount, java.util.UUID taskId, Long documentVersion) {
        public IngestResult(Long documentId, int chunkCount) { this(documentId, chunkCount, null, null); }
    }
}
