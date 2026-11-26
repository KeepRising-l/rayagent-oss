package cn.ray.application.kb.service;

import cn.ray.application.kb.model.DocumentChunkEntity;
import cn.ray.application.kb.model.DocumentEntity;
import cn.ray.application.kb.port.DocumentChunkRepository;
import cn.ray.application.kb.port.DocumentRepository;
import cn.ray.application.kb.port.EmbeddingPort;
import cn.ray.application.kb.port.KeywordIndexPort;
import cn.ray.application.kb.ingestion.IngestionTask;
import cn.ray.application.kb.ingestion.IngestionTaskRepository;
import cn.ray.application.kb.service.chunk.AdaptiveChunker;
import cn.ray.application.kb.service.chunk.TextChunker;
import cn.ray.domain.types.enums.DocumentStatus;
import cn.ray.domain.types.exception.BizException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 知识库写入服务（REQ-V2 F-52）
 *
 * <p>智能问答回答完成后，经<b>用户确认</b>把 Agent 输出的 Markdown 写入知识库：
 * <ul>
 *   <li>新建文档：受 20 篇上限约束，文档归属到会话作用域标签；</li>
 *   <li>追加已有文档：写到末尾、保持 Document ID（历史引用继续有效）；</li>
 *   <li>权限：只提供「写入」，<b>不提供删除</b>（Agent 无删除权限）。</li>
 * </ul>
 */
@Slf4j
public class KnowledgeWriteService {

    private final DocumentIngestService documentIngestService;
    private final DocumentRepository<DocumentEntity> documentRepository;
    private final DocumentChunkRepository<DocumentChunkEntity> chunkRepository;
    private final EmbeddingPort embeddingPort;
    private final TextChunker textChunker;
    private final AdaptiveChunker adaptiveChunker;
    private final TransactionTemplate transactions;
    private final KeywordIndexPort keywordIndex;
    private final IngestionTaskRepository ingestionTasks;

    private int maxDocumentsPerUser = 20;

    private static final int MAX_CONTENT_LENGTH = 100_000;

    public KnowledgeWriteService(DocumentIngestService documentIngestService,
                                 DocumentRepository<DocumentEntity> documentRepository,
                                 DocumentChunkRepository<DocumentChunkEntity> chunkRepository,
                                 EmbeddingPort embeddingPort,
                                 TextChunker textChunker,
                                 TransactionTemplate transactions,
                                 KeywordIndexPort keywordIndex,
                                 IngestionTaskRepository ingestionTasks) {
        this(documentIngestService, documentRepository, chunkRepository, embeddingPort,
                textChunker, null, transactions, keywordIndex, ingestionTasks);
    }

    public KnowledgeWriteService(DocumentIngestService documentIngestService,
                                 DocumentRepository<DocumentEntity> documentRepository,
                                 DocumentChunkRepository<DocumentChunkEntity> chunkRepository,
                                 EmbeddingPort embeddingPort,
                                 TextChunker textChunker,
                                 AdaptiveChunker adaptiveChunker,
                                 TransactionTemplate transactions,
                                 KeywordIndexPort keywordIndex,
                                 IngestionTaskRepository ingestionTasks) {
        this.documentIngestService = documentIngestService;
        this.documentRepository = documentRepository;
        this.chunkRepository = chunkRepository;
        this.embeddingPort = embeddingPort;
        this.textChunker = textChunker;
        this.adaptiveChunker = adaptiveChunker;
        this.transactions = transactions;
        this.keywordIndex = keywordIndex;
        this.ingestionTasks = ingestionTasks;
    }

    public void setMaxDocumentsPerUser(int max) {
        this.maxDocumentsPerUser = max;
    }

    private static void checkContentLength(String markdown) {
        if (markdown != null && markdown.length() > MAX_CONTENT_LENGTH) {
            throw new BizException(400, "写入内容超过上限（" + MAX_CONTENT_LENGTH / 1000 + "K 字符），请拆分后写入");
        }
    }

    /**
     * 新建文档写入
     *
     * @param title 文档标题（缺省用前 30 字）
     * @param tag   归属标签（F-52：归属到会话作用域标签）
     */
    public WriteResult writeNew(Long userId, String title, String tag, String markdown) {
        if (markdown == null || markdown.isBlank()) {
            throw new BizException(400, "写入内容不能为空");
        }
        checkContentLength(markdown);
        long count = documentRepository.countByUserIdAndStatusNot(userId, DocumentStatus.FAILED);
        if (count >= maxDocumentsPerUser) {
            throw new BizException(400, "知识库已满（" + maxDocumentsPerUser + " 篇），只能追加到已有文档");
        }
        String fileName = (title == null || title.isBlank())
                ? "回写-" + System.currentTimeMillis() + ".md"
                : (title.endsWith(".md") ? title : title + ".md");

        var result = documentIngestService.ingest(fileName,
                new ByteArrayInputStream(markdown.getBytes(StandardCharsets.UTF_8)),
                userId, tag);
        log.info("[Write] 新建文档 docId={}, chunks={}, tag={}", result.documentId(), result.chunkCount(), tag);
        return new WriteResult(result.documentId(), result.chunkCount(), "NEW");
    }

    /**
     * 追加到已有文档末尾（保持 Document ID）
     */
    public WriteResult appendTo(Long userId, Long documentId, String markdown) {
        if (markdown == null || markdown.isBlank()) {
            throw new BizException(400, "写入内容不能为空");
        }
        checkContentLength(markdown);
        DocumentEntity doc = documentRepository.findById(documentId)
                .orElseThrow(() -> new BizException(404, "文档不存在"));
        if (!doc.getUserId().equals(userId)) {
            throw new BizException(403, "无权写入此文档");
        }
        if (Boolean.TRUE.equals(doc.getIsDeleted())) {
            throw new BizException(400, "文档已删除，无法追加");
        }

        List<AdaptiveChunker.Chunk> structuredChunks;
        List<String> chunkTexts;
        if (adaptiveChunker != null) {
            String targetFileName = (doc.getFileName() == null || doc.getFileName().isBlank())
                    ? "append.md" : doc.getFileName();
            structuredChunks = adaptiveChunker.chunk(markdown, targetFileName);
            if (structuredChunks.isEmpty()) {
                throw new BizException(400, "内容分块为空");
            }
            chunkTexts = structuredChunks.stream()
                    .map(DocumentIngestService::enrichWithBreadcrumb)
                    .toList();
        } else {
            structuredChunks = null;
            chunkTexts = textChunker.chunk(markdown);
            if (chunkTexts.isEmpty()) {
                throw new BizException(400, "内容分块为空");
            }
        }

        List<float[]> embeddings = embeddingPort.embedBatch(chunkTexts);
        if (embeddings.size() != chunkTexts.size()) {
            throw new BizException(500, "向量数量与分块数量不一致: " + embeddings.size() + " vs " + chunkTexts.size());
        }
        return transactions.execute(tx -> {
            DocumentEntity current = documentRepository.findByIdForUpdate(documentId)
                    .orElseThrow(() -> new BizException(404, "文档不存在"));
            if (!current.getUserId().equals(userId)) throw new BizException(403, "无权写入此文档");
            boolean ingesting = ingestionTasks.latest(List.of(documentId), userId).stream().anyMatch(task ->
                    List.of(IngestionTask.Status.PENDING, IngestionTask.Status.PUBLISHED,
                            IngestionTask.Status.PROCESSING).contains(task.status()));
            if (ingesting) throw new BizException(409, "文档正在入库，请完成后再追加");
            ingestionTasks.cancelForDocument(documentId);
            ingestionTasks.nextDocumentVersion(documentId);
            List<DocumentChunkEntity> existing = chunkRepository.findByDocumentId(documentId);
            int nextIndex = existing.stream().mapToInt(DocumentChunkEntity::getChunkIndex).max().orElse(-1) + 1;
            String original = current.getFullText() == null
                    ? existing.stream().sorted(java.util.Comparator.comparingInt(DocumentChunkEntity::getChunkIndex))
                        .map(DocumentChunkEntity::getContent).collect(java.util.stream.Collectors.joining("\n\n"))
                    : current.getFullText();
            int baseOffset = original.isBlank() ? 0 : original.length() + 2;

            List<DocumentChunkEntity> entities = new ArrayList<>();
            for (int i = 0; i < chunkTexts.size(); i++) {
                AdaptiveChunker.Chunk sc = structuredChunks != null ? structuredChunks.get(i) : null;
                entities.add(DocumentChunkEntity.builder()
                        .documentId(documentId)
                        .userId(userId)
                        .content(chunkTexts.get(i))
                        .embedding(embeddings.get(i))
                        .chunkIndex(nextIndex + i)
                        .startOffset(sc == null ? null : baseOffset + sc.startOffset())
                        .endOffset(sc == null ? null : baseOffset + sc.endOffset())
                        .chunkType(sc == null ? null : sc.chunkType())
                        .metadata(sc == null || sc.metadata() == null ? null : AdaptiveChunker.toJson(sc.metadata()))
                        .build());
            }
            chunkRepository.saveAll(entities);
            keywordIndex.rebuild(documentId, userId);
            String fullText = original.isBlank() ? markdown : original + "\n\n" + markdown;
            current.setFullText(fullText);
            current.setCharCount(fullText.length());
            current.setWordCount(fullText.length());
            current.setStatus("READY");
            current.setProcessingStartedAt(null);
            current.setProcessingFinishedAt(LocalDateTime.now());
            current.setErrorMessage(null);
            documentRepository.save(current);
            log.info("[Write] 追加文档 docId={}, 新增 {} 块, 从 index={}", documentId, entities.size(), nextIndex);
            return new WriteResult(documentId, entities.size(), "APPEND");
        });
    }

    public record WriteResult(Long documentId, int chunkCount, String mode) {}
}
