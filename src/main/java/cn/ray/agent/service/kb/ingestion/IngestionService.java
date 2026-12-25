package cn.ray.agent.service.kb.ingestion;

import cn.ray.agent.client.EmbeddingClient;
import cn.ray.agent.common.BizException;
import cn.ray.agent.common.PageResult;
import cn.ray.agent.entity.DocumentChunkEntity;
import cn.ray.agent.entity.DocumentEntity;
import cn.ray.agent.entity.IngestionTaskEntity;
import cn.ray.agent.mapper.DocumentChunkMapper;
import cn.ray.agent.mapper.DocumentMapper;
import cn.ray.agent.mapper.IngestionTaskMapper;
import cn.ray.agent.service.evolution.EvolutionService;
import cn.ray.agent.service.kb.rag.Bm25Searcher;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.InputStream;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 知识库文档可靠异步入库核心服务（本地消息表 Outbox + RabbitMQ + 乐观锁租约 + 事务拆分）。
 *
 * 面试三大灵魂设计点：
 * 1. 为什么不写完数据库直接在事务里发 MQ？（本地消息表 Outbox）
 *    如果在 @Transactional 里调 rabbitTemplate.send()，一旦 MQ 网络抖动卡住会拖死数据库连接；
 *    如果在事务提交后发 MQ，万一刚提交完进程重启，消息就永久丢了，文档永远卡在 PENDING！
 *    把 Document 和 IngestionTask 放在同一个本地数据库短事务里写入，再由定时任务扫描异步发 MQ，100% 不丢任务。
 *
 * 2. 为什么消费端要把「解析 + 调 Embedding」放在数据库事务外面？
 *    Tika 解析 PDF 和公网调 Embedding 模型往往耗时 3~15 秒，如果整个方法加 @Transactional，
 *    数据库连接池（默认仅 10 个连接）瞬间就会被几个上传任务占满耗尽，导致线上聊天和登录全部挂掉！
 *
 * 3. 为什么消费前要抢 lease_token 乐观锁、提交时要核对 ingest_version？
 *    MQ 保证的是 At-Least-Once（至少投递一次），重复消息或用户连续覆盖同名文档很常见；
 *    靠 WHERE status IN ('PENDING','PUBLISHED') 抢锁 + 提交时校验 lease_token 与 ingest_version，
 *    彻底杜绝重复写入两份分块或旧任务覆盖新文档。
 */
@Slf4j
@Service
public class IngestionService {

    private static final int BATCH_INSERT_LIMIT = 500;
    private static final Set<String> SUPPORTED_EXT = Set.of("pdf", "docx", "txt", "md", "markdown");

    private final DocumentMapper documentMapper;
    private final IngestionTaskMapper taskMapper;
    private final DocumentChunkMapper chunkMapper;
    private final Bm25Searcher bm25Searcher;
    private final LocalFileStore fileStore;
    private final DocumentParseChunker parseChunker;
    private final EmbeddingClient embeddingClient;
    private final TransactionTemplate transactionTemplate;
    private final ObjectProvider<IngestionTaskDispatcher> taskDispatcherProvider;
    private final ObjectProvider<EvolutionService> evolutionServiceProvider;

    @Value("${kb.max-file-size:20971520}")
    private long maxFileSize = 20_971_520L;

    @Value("${kb.max-documents-per-user:200}")
    private int maxDocumentsPerUser = 200;

    @Value("${kb.ingestion.max-attempts:3}")
    private int maxAttempts = 3;

    @Value("${kb.ingestion.lease-seconds:900}")
    private int leaseSeconds = 900;

    @Value("${kb.ingestion.retry-delay-seconds:30}")
    private int retryDelaySeconds = 30;

    @Autowired
    public IngestionService(DocumentMapper documentMapper,
                            IngestionTaskMapper taskMapper,
                            DocumentChunkMapper chunkMapper,
                            Bm25Searcher bm25Searcher,
                            LocalFileStore fileStore,
                            DocumentParseChunker parseChunker,
                            EmbeddingClient embeddingClient,
                            TransactionTemplate transactionTemplate,
                            ObjectProvider<IngestionTaskDispatcher> taskDispatcherProvider,
                            ObjectProvider<EvolutionService> evolutionServiceProvider) {
        this.documentMapper = documentMapper;
        this.taskMapper = taskMapper;
        this.chunkMapper = chunkMapper;
        this.bm25Searcher = bm25Searcher;
        this.fileStore = fileStore;
        this.parseChunker = parseChunker;
        this.embeddingClient = embeddingClient;
        this.transactionTemplate = transactionTemplate;
        this.taskDispatcherProvider = taskDispatcherProvider;
        this.evolutionServiceProvider = evolutionServiceProvider;
    }

    public IngestionService(DocumentMapper documentMapper,
                            IngestionTaskMapper taskMapper,
                            DocumentChunkMapper chunkMapper,
                            Bm25Searcher bm25Searcher,
                            LocalFileStore fileStore,
                            DocumentParseChunker parseChunker,
                            EmbeddingClient embeddingClient,
                            TransactionTemplate transactionTemplate,
                            ObjectProvider<IngestionTaskDispatcher> taskDispatcherProvider) {
        this(documentMapper, taskMapper, chunkMapper, bm25Searcher, fileStore, parseChunker,
                embeddingClient, transactionTemplate, taskDispatcherProvider, null);
    }

    public record UploadRequest(
            String fileName,
            String title,
            long fileSize,
            InputStream input,
            Long userId,
            String tag,
            boolean overwrite
    ) {
        public static UploadRequest fromHttp(String fileName, long fileSize, InputStream input,
                                             Long userId, String tag, boolean overwrite) {
            return new UploadRequest(fileName, null, fileSize, input, userId, tag, overwrite);
        }

        public static UploadRequest of(String fileName, String title, InputStream input,
                                       Long userId, String tag, boolean overwrite) {
            return new UploadRequest(fileName, title, -1L, input, userId, tag, overwrite);
        }
    }

    public record SubmitResult(Long documentId, String taskId, long documentVersion) {}

    public record DocumentSummary(
            Long id,
            String title,
            String fileName,
            String tag,
            String status,
            Integer charCount,
            int chunkCount,
            String errorMessage,
            String taskId,
            String taskStatus,
            LocalDateTime createdAt
    ) {}

    /**
     * 第 1 阶段（上传受理）：校验格式与大小 -> 落盘源文件 -> 短事务内原子核验重名/配额并写 Document 与 Outbox 任务表。
     */
    public SubmitResult submitUpload(UploadRequest request) {
        if (request == null || request.input() == null || request.fileSize() == 0L) {
            throw new BizException(400, "上传文件不能为空");
        }
        if (request.fileSize() > maxFileSize) {
            throw new BizException(400, "文件大小超出上限（最大 20MB）");
        }
        String fileName = request.fileName();
        String ext = extractExt(fileName);
        if (!SUPPORTED_EXT.contains(ext)) {
            throw new BizException(400, "不支持的文件格式，仅支持 pdf / docx / txt / md");
        }

        String title = (request.title() == null || request.title().isBlank())
                ? stripExt(fileName) : request.title().trim();
        String cleanTag = (request.tag() == null || request.tag().isBlank())
                ? title : request.tag().trim();
        Long userId = request.userId();

        String storageKey = fileStore.save(request.input());
        SubmitResult accepted;
        try {
            accepted = transactionTemplate.execute(status -> {
                DocumentEntity existing = documentMapper.findByUserIdAndTitle(userId, title);
                long version;
                Long docId;
                if (existing == null) {
                    if (documentMapper.countActiveByUserId(userId) >= maxDocumentsPerUser) {
                        throw new BizException(400, "知识库文档数量已达上限");
                    }
                    DocumentEntity doc = DocumentEntity.builder()
                            .userId(userId)
                            .title(title)
                            .fileName(fileName)
                            .tag(cleanTag)
                            .status("PENDING")
                            .ingestVersion(1L)
                            .build();
                    documentMapper.insertDocument(doc);
                    docId = doc.getId();
                    version = 1L;
                } else {
                    if (!request.overwrite()) {
                        throw new BizException(409, "已存在同名文档，如需覆盖请传 overwrite=true");
                    }
                    taskMapper.cancelActiveForDocument(existing.getId());
                    // 如果旧文档已有分块，覆盖处理期间保持 READY 让用户仍能搜到旧版，无缝切换
                    String interimStatus = chunkMapper.countByDocumentId(existing.getId()) > 0 ? "READY" : "PENDING";
                    documentMapper.prepareForIngest(existing.getId(), fileName, cleanTag, interimStatus);
                    DocumentEntity refreshed = documentMapper.findById(existing.getId());
                    docId = refreshed.getId();
                    version = refreshed.getIngestVersion();
                }

                String taskId = UUID.randomUUID().toString();
                IngestionTaskEntity task = IngestionTaskEntity.builder()
                        .id(taskId)
                        .documentId(docId)
                        .userId(userId)
                        .documentVersion(version)
                        .storageKey(storageKey)
                        .fileName(fileName)
                        .tag(cleanTag)
                        // 减 1 秒兜底避免跨节点微弱时钟偏差或 H2 TIMESTAMP(6) 四舍五入导致新任务刚入库就被 claimTask 跳过
                        .nextAttemptAt(LocalDateTime.now().minusSeconds(1))
                        .build();
                taskMapper.insertTask(task);
                return new SubmitResult(docId, taskId, version);
            });
        } catch (RuntimeException e) {
            // 事务因 409 同名冲突或 400 配额上限回滚时，立即清理刚落盘的孤儿源文件
            fileStore.deleteQuietly(storageKey);
            throw e;
        }

        // 事务提交后尝试立即触发一次投递以降低首秒延迟；就算此次投递失败，后台 @Scheduled 也会兜底重发
        try {
            dispatchOutbox();
        } catch (Exception ignored) {
        }
        return accepted;
    }

    /**
     * 分页查询用户文档列表：直接复用 document.chunk_count 并用 IN 批量回填最新入库任务，彻底消除 2×N+1 循环查库。
     */
    public PageResult<DocumentSummary> listDocuments(Long userId, int page, int size, String keyword) {
        int safePage = Math.max(1, page);
        int safeSize = Math.min(50, Math.max(1, size));
        long total = documentMapper.countPageByUserId(userId, keyword);
        int totalPages = (int) Math.ceil((double) total / safeSize);
        List<DocumentEntity> docs = documentMapper.findPageByUserId(
                userId, keyword, (safePage - 1) * safeSize, safeSize);
        if (docs.isEmpty()) {
            return new PageResult<>(safePage, safeSize, total, totalPages, List.of());
        }

        List<Long> docIds = docs.stream().map(DocumentEntity::getId).toList();
        List<IngestionTaskEntity> latestTasks = taskMapper.findLatestByDocumentIds(userId, docIds);
        Map<Long, IngestionTaskEntity> taskByDocId = new HashMap<>(latestTasks.size());
        for (IngestionTaskEntity t : latestTasks) {
            taskByDocId.putIfAbsent(t.getDocumentId(), t);
        }

        List<DocumentSummary> records = docs.stream().map(doc -> {
            IngestionTaskEntity latestTask = taskByDocId.get(doc.getId());
            return new DocumentSummary(
                    doc.getId(),
                    doc.getTitle(),
                    doc.getFileName(),
                    doc.getTag(),
                    doc.getStatus(),
                    doc.getCharCount(),
                    doc.getChunkCount() == null ? 0 : doc.getChunkCount(),
                    doc.getErrorMessage(),
                    latestTask == null ? null : latestTask.getId(),
                    latestTask == null ? null : latestTask.getStatus(),
                    doc.getCreatedAt()
            );
        }).toList();

        return new PageResult<>(safePage, safeSize, total, totalPages, records);
    }

    public record ChunkView(Long chunkId, Integer chunkIndex, String content) {}

    public record DocumentChunksView(
            Long documentId,
            String title,
            String fileName,
            String tag,
            String status,
            List<ChunkView> chunks
    ) {}

    public DocumentChunksView getDocumentChunks(Long documentId, Long userId) {
        DocumentEntity doc = documentMapper.findById(documentId);
        if (doc == null || (userId != null && !userId.equals(doc.getUserId()))) {
            throw new BizException(404, "文档不存在");
        }
        List<DocumentChunkEntity> entities = chunkMapper.listByDocumentId(documentId);
        List<ChunkView> views = entities.stream()
                .map(c -> new ChunkView(c.getId(), c.getChunkIndex(), c.getContent()))
                .toList();
        return new DocumentChunksView(
                doc.getId(),
                doc.getTitle(),
                doc.getFileName(),
                doc.getTag(),
                doc.getStatus(),
                views
        );
    }

    public Map<String, Object> getDocumentFullText(Long documentId, Long userId) {
        DocumentEntity doc = documentMapper.findById(documentId);
        if (doc == null || (userId != null && !userId.equals(doc.getUserId()))) {
            throw new BizException(404, "文档不存在");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("documentId", doc.getId());
        out.put("title", doc.getTitle());
        out.put("fileName", doc.getFileName());
        out.put("tag", doc.getTag());
        out.put("status", doc.getStatus());
        out.put("fullText", doc.getFullText() == null ? "" : doc.getFullText());
        return out;
    }

    public List<String> listTags(Long userId) {
        return documentMapper.listDistinctTagsByUserId(userId);
    }

    /**
     * 定时补偿调度入口：回收宕机消费者的过期租约并扫描本地 Outbox 表投递 MQ 消息。
     */
    @Scheduled(initialDelayString = "${kb.ingestion.initial-delay-ms:3000}",
               fixedDelayString = "${kb.ingestion.dispatch-interval-ms:3000}")
    public void recoverAndDispatch() {
        recoverExpiredLeases();
        dispatchOutbox();
    }

    /**
     * 第 2 阶段（Outbox 投递器）：
     * 1) 短事务内 FOR UPDATE SKIP LOCKED 抢占待投递任务并顺延投递租约后立刻释放锁；
     * 2) 事务外经由 IngestionTaskDispatcher 逐条投递并拿到确认后再回标 PUBLISHED（不让 MQ 阻塞数据库连接）。
     */
    public int dispatchOutbox() {
        IngestionTaskDispatcher dispatcher = taskDispatcherProvider.getIfAvailable();
        if (dispatcher == null) {
            return 0;
        }
        LocalDateTime now = LocalDateTime.now();
        List<IngestionTaskEntity> tasks = transactionTemplate.execute(status -> {
            List<IngestionTaskEntity> locked = taskMapper.findPublishableTasks(now, now.minusMinutes(3), 20);
            if (locked != null && !locked.isEmpty()) {
                List<String> ids = locked.stream().map(IngestionTaskEntity::getId).toList();
                taskMapper.deferPublishClaim(ids, now.plusSeconds(15), now);
            }
            return locked;
        });
        if (tasks == null || tasks.isEmpty()) {
            return 0;
        }
        int sent = 0;
        for (IngestionTaskEntity task : tasks) {
            try {
                dispatcher.publish(new IngestionTaskEntity.TaskMessage(task.getId(), task.getDocumentVersion()));
                taskMapper.markPublished(task.getId(), LocalDateTime.now());
                sent++;
            } catch (Exception e) {
                taskMapper.markPublishFailed(task.getId(), LocalDateTime.now().plusSeconds(10));
                log.warn("[Outbox] 任务投递 MQ 未确认，稍后自动重试 taskId={}: {}", task.getId(), e.getMessage());
                break;
            }
        }
        return sent;
    }

    /**
     * 第 3 阶段（MQ 消费者处理）：抢占乐观锁租约 -> 事务外解析与向量化 -> 短事务原子替换分块与倒排索引。
     */
    public void processTask(IngestionTaskEntity.TaskMessage msg) {
        if (msg == null || msg.taskId() == null || msg.taskId().isBlank()) {
            return;
        }
        IngestionTaskEntity initial = taskMapper.findById(msg.taskId());
        if (initial == null) {
            return;
        }

        // 1. 数据库条件更新抢占租约（防重复消费）
        String leaseToken = UUID.randomUUID().toString();
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime leaseUntil = now.plusSeconds(Math.max(30, leaseSeconds));
        int claimed = taskMapper.claimTask(msg.taskId(), leaseToken, leaseUntil, now);
        if (claimed == 0) {
            log.info("[Ingestion] 任务已被消费或无需处理，幂等跳过 taskId={}", msg.taskId());
            return;
        }

        IngestionTaskEntity task = taskMapper.findById(msg.taskId());
        DocumentEntity doc = documentMapper.findByIdIncludingDeleted(task.getDocumentId());
        if (doc == null || Boolean.TRUE.equals(doc.getIsDeleted())
                || !doc.getIngestVersion().equals(task.getDocumentVersion())) {
            taskMapper.cancelTask(task.getId());
            log.info("[Ingestion] 文档已删除或存在更新版本，跳过旧任务 taskId={}", task.getId());
            return;
        }

        try {
            // 2. 事务外执行重度 IO 与公网模型调用（绝不占用数据库连接！）
            DocumentParseChunker.ParseOutcome parsed;
            try (InputStream in = fileStore.open(task.getStorageKey())) {
                parsed = parseChunker.parseAndChunk(in, task.getFileName());
            }
            List<String> textsToEmbed = parsed.chunks().stream()
                    .map(DocumentParseChunker.ParsedChunk::textToEmbed)
                    .toList();
            List<float[]> vectors = embeddingClient.embedBatch(textsToEmbed);

            // 在事务外经由 BM25 模块一次性完成分词并预存每块的 token_count 与文档级统计汇总
            List<DocumentChunkEntity> chunkEntities = new ArrayList<>(parsed.chunks().size());
            Map<Integer, Map<String, Integer>> chunkTfByIndex = new LinkedHashMap<>(parsed.chunks().size());
            int indexedChunkCount = 0;
            long totalDocTokens = 0L;
            for (int i = 0; i < parsed.chunks().size(); i++) {
                DocumentParseChunker.ParsedChunk pc = parsed.chunks().get(i);
                Bm25Searcher.PreparedChunkTerms prepared = bm25Searcher.prepareChunkTerms(pc.content());
                int tokenCount = prepared.tokenCount();
                if (tokenCount > 0) {
                    indexedChunkCount++;
                    totalDocTokens += tokenCount;
                }
                chunkTfByIndex.put(pc.chunkIndex(), prepared.termFrequencies());
                chunkEntities.add(DocumentChunkEntity.builder()
                        .documentId(task.getDocumentId())
                        .userId(task.getUserId())
                        .content(pc.content())
                        .embeddingText(DocumentChunkMapper.toVectorLiteral(vectors.get(i)))
                        .chunkIndex(pc.chunkIndex())
                        .startOffset(pc.startOffset())
                        .endOffset(pc.endOffset())
                        .tokenCount(tokenCount)
                        .chunkType("paragraph")
                        .metadata(null)
                        .build());
            }
            final int readyChunkCount = indexedChunkCount;
            final long readyTotalTokens = totalDocTokens;

            // 3. 短事务原子提交：核对租约与版本号 -> 清旧块 -> 批量插新块与 BM25 词频 -> 标为 READY
            transactionTemplate.executeWithoutResult(status -> {
                DocumentEntity latestDoc = documentMapper.findByIdIncludingDeleted(task.getDocumentId());
                if (latestDoc == null || Boolean.TRUE.equals(latestDoc.getIsDeleted())
                        || !latestDoc.getIngestVersion().equals(task.getDocumentVersion())) {
                    taskMapper.cancelTask(task.getId());
                    return;
                }
                if (taskMapper.completeTask(task.getId(), leaseToken) == 0) {
                    throw new IllegalStateException("任务租约已失效，放弃本次旧消费者提交");
                }

                bm25Searcher.deleteDocumentIndex(task.getDocumentId());
                chunkMapper.deleteByDocumentId(task.getDocumentId());

                for (int i = 0; i < chunkEntities.size(); i += BATCH_INSERT_LIMIT) {
                    chunkMapper.batchInsertChunks(chunkEntities.subList(i, Math.min(i + BATCH_INSERT_LIMIT, chunkEntities.size())));
                }

                // 取出刚插入分块的自增主键，交由 BM25 模块批量写入倒排表
                List<DocumentChunkEntity> savedChunks = chunkMapper.listByDocumentId(task.getDocumentId());
                bm25Searcher.writeDocumentIndex(task.getUserId(), savedChunks, chunkTfByIndex);

                documentMapper.markReady(task.getDocumentId(), task.getDocumentVersion(),
                        parsed.fullText(), parsed.fullText().length(), parsed.docType(),
                        readyChunkCount, readyTotalTokens);
            });
            log.info("[Ingestion] 文档异步入库完成 docId={} chunks={}", task.getDocumentId(), chunkEntities.size());
            // 文档 READY 后非阻塞派发 Wiki 增量编译任务（不阻断原文档入库状态）
            EvolutionService evo = evolutionServiceProvider == null ? null : evolutionServiceProvider.getIfAvailable();
            if (evo != null) {
                try {
                    evo.submitDocumentCompile(task.getUserId(), task.getDocumentId(), task.getDocumentVersion());
                } catch (Exception evoErr) {
                    log.warn("[Ingestion] 派发 Wiki 增量编译任务失败（不影响文档入库）docId={}: {}",
                            task.getDocumentId(), evoErr.getMessage());
                }
            }
        } catch (Exception e) {
            handleProcessFailure(task, leaseToken, e);
        }
    }

    private void handleProcessFailure(IngestionTaskEntity task, String leaseToken, Exception failure) {
        String errMsg = truncateError(failure.getMessage());
        // 参数错误（如空文档）直接终态失败；网络波动等异常在 maxAttempts 内延迟重试
        boolean nonRetryable = failure instanceof IllegalArgumentException
                || (failure instanceof BizException biz && biz.getCode() == 400);
        if (!nonRetryable && task.getAttempts() < maxAttempts) {
            LocalDateTime nextTime = LocalDateTime.now().plusSeconds(Math.max(5, retryDelaySeconds));
            taskMapper.scheduleRetry(task.getId(), leaseToken, nextTime, errMsg);
            log.warn("[Ingestion] 入库失败已安排第 {}/{} 次重试 taskId={}: {}",
                    task.getAttempts(), maxAttempts, task.getId(), errMsg);
            return;
        }
        transactionTemplate.executeWithoutResult(status -> {
            taskMapper.failTask(task.getId(), leaseToken, errMsg);
            if (chunkMapper.countByDocumentId(task.getDocumentId()) == 0) {
                documentMapper.markFailed(task.getDocumentId(), task.getDocumentVersion(), errMsg);
            }
        });
        log.error("[Ingestion] 入库最终失败 taskId={} docId={}", task.getId(), task.getDocumentId(), failure);
    }

    /**
     * 恢复因消费者宕机导致租约过期的僵死任务（短事务 + FOR UPDATE SKIP LOCKED 防止多实例同时恢复同一任务）。
     */
    public void recoverExpiredLeases() {
        transactionTemplate.executeWithoutResult(status -> {
            List<IngestionTaskEntity> expired = taskMapper.findExpiredProcessingTasks(LocalDateTime.now());
            if (expired == null || expired.isEmpty()) {
                return;
            }
            for (IngestionTaskEntity task : expired) {
                if (task.getAttempts() < maxAttempts) {
                    taskMapper.resetExpiredTaskToPending(task.getId(), task.getLeaseUntil());
                } else {
                    taskMapper.markExpiredTaskFailed(task.getId(), task.getLeaseUntil(), "处理超时且达最大重试次数");
                    if (chunkMapper.countByDocumentId(task.getDocumentId()) == 0) {
                        documentMapper.markFailed(task.getDocumentId(), task.getDocumentVersion(), "入库处理超时");
                    }
                }
            }
        });
    }

    public IngestionTaskEntity getTask(String taskId, Long userId) {
        IngestionTaskEntity task = taskMapper.findById(taskId);
        if (task == null || !task.getUserId().equals(userId)) {
            throw new BizException(404, "入库任务不存在");
        }
        return task;
    }

    public void deleteDocument(Long documentId, Long userId) {
        DocumentEntity doc = documentMapper.findById(documentId);
        if (doc == null || !doc.getUserId().equals(userId)) {
            throw new BizException(404, "文档不存在或无权删除");
        }
        transactionTemplate.executeWithoutResult(status -> {
            taskMapper.cancelActiveForDocument(documentId);
            bm25Searcher.deleteDocumentIndex(documentId);
            chunkMapper.deleteByDocumentId(documentId);
            documentMapper.softDelete(documentId, userId);
        });
    }

    private static String truncateError(String msg) {
        if (msg == null || msg.isBlank()) {
            return "文档处理异常";
        }
        return msg.length() <= 450 ? msg : msg.substring(0, 450);
    }

    private static String extractExt(String fileName) {
        if (fileName == null || !fileName.contains(".")) {
            return "";
        }
        return fileName.substring(fileName.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
    }

    private static String stripExt(String fileName) {
        if (fileName == null) {
            return "未命名文档";
        }
        int dot = fileName.lastIndexOf('.');
        return dot > 0 ? fileName.substring(0, dot) : fileName;
    }
}
