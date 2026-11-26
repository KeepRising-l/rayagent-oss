package cn.ray.application.kb.ingestion;

import cn.ray.application.kb.service.DocumentIngestService;
import cn.ray.application.kb.model.DocumentChunkEntity;
import cn.ray.application.kb.model.DocumentEntity;
import cn.ray.application.kb.port.DocumentChunkRepository;
import cn.ray.application.kb.port.DocumentRepository;
import cn.ray.domain.types.exception.BizException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** 受理、消费、恢复都围绕数据库任务；耗时解析和外部模型请求不占数据库事务。 */
@Slf4j
public class IngestionService {
    private final DocumentIngestService ingest;
    private final DocumentRepository<DocumentEntity> documents;
    private final DocumentChunkRepository<DocumentChunkEntity> chunks;
    private final IngestionTaskRepository tasks;
    private final SourceFileStore files;
    private final TransactionTemplate transactions;
    private final int maxAttempts;
    private final Duration lease;
    private final Duration retryDelay;
    private final ConcurrentHashMap<UUID, UUID> active = new ConcurrentHashMap<>();

    public IngestionService(DocumentIngestService ingest, DocumentRepository<DocumentEntity> documents,
                            DocumentChunkRepository<DocumentChunkEntity> chunks, IngestionTaskRepository tasks,
                            SourceFileStore files, TransactionTemplate transactions,
                            int maxAttempts, Duration lease, Duration retryDelay) {
        if (maxAttempts < 1 || lease.toSeconds() < 1 || retryDelay.isNegative()) {
            throw new IllegalArgumentException("无效的入库任务配置");
        }
        this.ingest = ingest;
        this.documents = documents;
        this.chunks = chunks;
        this.tasks = tasks;
        this.files = files;
        this.transactions = transactions;
        this.maxAttempts = maxAttempts;
        this.lease = lease;
        this.retryDelay = retryDelay;
    }

    public IngestionTask.Accepted submit(String fileName, InputStream input, Long userId,
                                          String tag, Long overwriteDocumentId) {
        // 先持久化文件；数据库事务失败时文件保留，避免不确定的提交结果导致文件被误删。
        String storageKey = files.save(input);
        return transactions.execute(tx -> {
            DocumentEntity document = overwriteDocumentId == null
                    ? ingest.beginIngest(fileName, userId, tag)
                    : ownedDocument(overwriteDocumentId, userId);
            tasks.cancelForDocument(document.getId());
            long version = tasks.nextDocumentVersion(document.getId());
            document.setStatus(chunks.countByDocumentId(document.getId()) > 0 ? "READY" : "PENDING");
            document.setProcessingStartedAt(LocalDateTime.now());
            document.setProcessingFinishedAt(null);
            document.setErrorMessage(null);
            documents.save(document);
            UUID id = UUID.randomUUID();
            Instant now = Instant.now();
            tasks.insert(new IngestionTask(id, document.getId(), userId, version, storageKey, fileName,
                    tag, IngestionTask.Status.PENDING, 0, null, now, now));
            return new IngestionTask.Accepted(document.getId(), id, version, 0);
        });
    }

    /** 重复消息、旧版本消息和已删除文档只做幂等跳过。 */
    public void process(IngestionTask.Message message) {
        if (message == null || message.taskId() == null || message.formatVersion() != 1) {
            throw new IllegalArgumentException("不支持的入库消息");
        }
        IngestionTask task = tasks.find(message.taskId()).orElse(null);
        if (task == null || task.documentVersion() != message.documentVersion()) return;
        UUID token = UUID.randomUUID();
        boolean claimed = Boolean.TRUE.equals(transactions.execute(tx -> {
            DocumentEntity document = currentDocument(task);
            if (document == null) { tasks.cancel(task.id()); return false; }
            if (!tasks.claim(task.id(), token, lease, maxAttempts)) return false;
            if (!"READY".equals(document.getStatus())) document.setStatus("PARSING");
            documents.save(document);
            return true;
        }));
        if (!claimed) return;
        active.put(task.id(), token);
        try {
            DocumentIngestService.PreparedDocument prepared;
            try (InputStream input = files.open(task.storageKey())) {
                prepared = ingest.prepare(task.documentId(), task.userId(), input, task.fileName());
            }
            boolean committed = Boolean.TRUE.equals(transactions.execute(tx -> {
                DocumentEntity document = currentDocument(task);
                if (document == null) { tasks.cancel(task.id()); return false; }
                if (!tasks.ownsLease(task.id(), token)) return false;
                ingest.commitPrepared(document, prepared, task.fileName(), task.tag());
                if (!tasks.succeed(task.id(), token)) throw new IllegalStateException("入库任务租约已失效");
                return true;
            }));
            if (committed) {
                cleanupObsoleteSourceFiles(task.documentId(), task.storageKey());
            }
        } catch (Exception failure) {
            FailureDiagnosis diagnosis = diagnoseFailure(failure);
            // 日志记录脱敏后的原因，既方便排查，也不向客户端暴露本地路径或凭据。
            log.warn("[Ingestion] task={} docId={} file={} 处理失败，异常类型={}，retryable={}，原因={}",
                    task.id(), task.documentId(), task.fileName(),
                    failure.getClass().getSimpleName(), diagnosis.retryable(), diagnosis.logSummary());
            int effectiveMaxAttempts = diagnosis.retryable() ? maxAttempts : 1;
            transactions.executeWithoutResult(tx -> {
                DocumentEntity document = currentDocument(task);
                if (document == null) { tasks.cancel(task.id()); return; }
                tasks.fail(task.id(), token, effectiveMaxAttempts, retryDelay, diagnosis.taskErrorMessage())
                        .ifPresent(status -> updateDocumentAfterFailure(document, status, diagnosis.documentErrorMessage()));
            });
        } finally {
            active.remove(task.id(), token);
        }
    }

    public void heartbeat() {
        active.forEach((id, token) -> {
            try {
                if (!tasks.renew(id, token, lease)) {
                    active.remove(id, token);
                }
            } catch (RuntimeException failure) {
                log.warn("[Ingestion] task={} 租约续期暂时失败，将在下个心跳周期重试: {}", id, failure.getClass().getSimpleName());
            }
        });
    }

    public void recoverExpired() {
        for (IngestionTask task : tasks.expired(20)) {
            transactions.executeWithoutResult(tx -> {
                DocumentEntity document = currentDocument(task);
                if (document == null) { tasks.cancel(task.id()); return; }
                tasks.expire(task.id(), maxAttempts, retryDelay, "处理租约过期，任务已进入恢复流程")
                        .ifPresent(status -> updateDocumentAfterFailure(document, status, null));
            });
        }
    }

    public IngestionTask.View get(UUID id, Long userId) {
        return IngestionTask.View.of(ownedTask(id, userId));
    }

    public List<IngestionTask.View> latest(Collection<Long> ids, Long userId) {
        return tasks.latest(ids, userId).stream().map(IngestionTask.View::of).toList();
    }

    public IngestionTask.View retry(UUID id, Long userId) {
        IngestionTask task = ownedTask(id, userId);
        return transactions.execute(tx -> {
            DocumentEntity document = ownedDocument(task.documentId(), userId);
            if (!tasks.isCurrentVersion(task)) throw new BizException(409, "文档已有新版本，请重试最新任务");
            if (!tasks.retry(id)) throw new BizException(409, "仅失败任务可以重试");
            document.setStatus(chunks.countByDocumentId(document.getId()) > 0 ? "READY" : "PENDING");
            document.setProcessingFinishedAt(null);
            document.setProcessingStartedAt(LocalDateTime.now());
            document.setErrorMessage(null);
            documents.save(document);
            return get(id, userId);
        });
    }

    public int deleteDocument(Long id, Long userId) {
        return transactions.execute(tx -> {
            ownedDocument(id, userId);
            tasks.cancelForDocument(id);
            return ingest.deleteDocument(id);
        });
    }

    /**
     * 当已软删或失败文档的分片被清理后，优先基于持久化源文件重建入库任务；
     * 若源文件已不存在但数据库仍保留 full_text（如对话写回知识库），则将 full_text 落盘为源文件后重建入库任务。
     */
    public boolean restoreFromSourceIfAvailable(Long documentId, Long userId) {
        List<IngestionTask> latestList = tasks.latest(List.of(documentId), userId);
        IngestionTask prev = (latestList == null || latestList.isEmpty()) ? null : latestList.get(0);
        String storageKey = null;
        String taskFileName = null;
        String taskTag = null;
        if (prev != null && prev.storageKey() != null && !prev.storageKey().isBlank()) {
            try (InputStream probe = files.open(prev.storageKey())) {
                if (probe != null) {
                    storageKey = prev.storageKey();
                    taskFileName = prev.fileName();
                    taskTag = prev.tag();
                }
            } catch (Exception ignored) {
            }
        }
        if (storageKey == null) {
            DocumentEntity docSnapshot = documents.findByIdIncludingDeleted(documentId)
                    .or(() -> documents.findById(documentId))
                    .orElse(null);
            if (docSnapshot == null || !docSnapshot.getUserId().equals(userId)
                    || docSnapshot.getFullText() == null || docSnapshot.getFullText().isBlank()) {
                return false;
            }
            String savedKey = files.save(new ByteArrayInputStream(
                    docSnapshot.getFullText().getBytes(StandardCharsets.UTF_8)));
            if (savedKey == null || savedKey.isBlank()) {
                return false;
            }
            storageKey = savedKey;
            String baseTitle = (docSnapshot.getTitle() == null || docSnapshot.getTitle().isBlank())
                    ? "restored" : docSnapshot.getTitle().trim();
            taskFileName = baseTitle.toLowerCase(Locale.ROOT).endsWith(".md") ? baseTitle : baseTitle + ".md";
            taskTag = docSnapshot.getTag();
        }
        final String resolvedStorageKey = storageKey;
        final String resolvedFileName = taskFileName;
        final String resolvedTag = taskTag;
        return Boolean.TRUE.equals(transactions.execute(tx -> {
            DocumentEntity document = ownedDocumentIncludingDeleted(documentId, userId);
            documents.restoreById(documentId);
            tasks.cancelForDocument(documentId);
            long version = tasks.nextDocumentVersion(documentId);
            document.setIsDeleted(false);
            document.setStatus("PENDING");
            document.setProcessingStartedAt(LocalDateTime.now());
            document.setProcessingFinishedAt(null);
            document.setErrorMessage(null);
            documents.save(document);
            Instant now = Instant.now();
            tasks.insert(new IngestionTask(
                    UUID.randomUUID(),
                    documentId,
                    userId,
                    version,
                    resolvedStorageKey,
                    resolvedFileName != null ? resolvedFileName : document.getFileName(),
                    document.getTag() != null ? document.getTag() : resolvedTag,
                    IngestionTask.Status.PENDING,
                    0,
                    null,
                    now,
                    now
            ));
            return true;
        }));
    }

    private void cleanupObsoleteSourceFiles(Long documentId, String keepStorageKey) {
        try {
            List<String> obsoleteKeys = tasks.obsoleteStorageKeys(documentId, keepStorageKey);
            if (obsoleteKeys == null || obsoleteKeys.isEmpty()) return;
            for (String oldKey : obsoleteKeys) {
                if (oldKey != null && !oldKey.isBlank() && !oldKey.equals(keepStorageKey)) {
                    files.delete(oldKey);
                }
            }
        } catch (Exception e) {
            log.debug("[Ingestion] 清理旧版源文件忽略异常 docId={}: {}", documentId, e.getMessage());
        }
    }

    private IngestionTask ownedTask(UUID id, Long userId) {
        IngestionTask task = tasks.find(id).orElseThrow(() -> new BizException(404, "任务不存在"));
        if (!task.userId().equals(userId)) throw new BizException(404, "任务不存在");
        return task;
    }

    private DocumentEntity ownedDocument(Long id, Long userId) {
        DocumentEntity document = documents.findByIdForUpdate(id)
                .orElseThrow(() -> new BizException(404, "文档不存在"));
        if (!document.getUserId().equals(userId)) throw new BizException(403, "无权访问该文档");
        return document;
    }

    private DocumentEntity ownedDocumentIncludingDeleted(Long id, Long userId) {
        DocumentEntity document = documents.findByIdForUpdateIncludingDeleted(id)
                .or(() -> documents.findByIdForUpdate(id))
                .orElseThrow(() -> new BizException(404, "文档不存在"));
        if (!document.getUserId().equals(userId)) throw new BizException(403, "无权访问该文档");
        return document;
    }

    /** 所有路径都先锁文档，随后再操作任务，避免锁顺序交叉。 */
    private DocumentEntity currentDocument(IngestionTask task) {
        DocumentEntity document = documents.findByIdForUpdate(task.documentId()).orElse(null);
        return document != null && document.getUserId().equals(task.userId()) && tasks.isCurrentVersion(task)
                ? document : null;
    }

    private void updateDocumentAfterFailure(DocumentEntity document, IngestionTask.Status status, String specificMessage) {
        boolean usable = chunks.countByDocumentId(document.getId()) > 0;
        document.setStatus(usable ? "READY" : status == IngestionTask.Status.PENDING ? "PENDING" : "FAILED");
        document.setProcessingFinishedAt(status == IngestionTask.Status.PENDING ? null : LocalDateTime.now());
        if (specificMessage != null && !specificMessage.isBlank()) {
            document.setErrorMessage(usable ? specificMessage + "（已有可用内容保持不变）" : specificMessage);
        } else {
            document.setErrorMessage(status == IngestionTask.Status.PENDING
                    ? "任务处理失败，等待自动重试" : "任务处理失败，可重试；已有可用内容保持不变");
        }
        documents.save(document);
    }

    static FailureDiagnosis diagnoseFailure(Exception failure) {
        String raw = failure == null || failure.getMessage() == null ? "" : failure.getMessage();
        if (failure != null && failure.getCause() != null && failure.getCause().getMessage() != null) {
            raw = raw.isBlank() ? failure.getCause().getMessage() : raw + " | " + failure.getCause().getMessage();
        }
        String lower = raw.toLowerCase();
        String className = failure == null ? "" : failure.getClass().getSimpleName();
        String summary = raw.isBlank() ? className : (raw.length() > 180 ? raw.substring(0, 180) + "..." : raw);

        if ("EmbeddingConfigurationException".equals(className)
                || lower.contains("token is invalid")
                || lower.contains("30014")
                || lower.contains("embedding api 返回 401")
                || lower.contains("embedding api 返回 403")
                || lower.contains("embedding api 返回 http 401")
                || lower.contains("embedding api 返回 http 403")) {
            String msg = "向量服务密钥无效或未配置，请检查服务端 SILICONFLOW_API_KEY / embedding.api.key";
            return new FailureDiagnosis(false, msg, msg, summary);
        }
        if (lower.contains("embedding api 返回 402") || lower.contains("embedding api 返回 http 402")
                || lower.contains("insufficient")) {
            String msg = "向量服务账户余额不足，请检查硅基流动账户额度";
            return new FailureDiagnosis(false, msg, msg, summary);
        }
        if (raw.contains("文档解析结果为空")) {
            String msg = "文档未提取到有效文本（可能为空白文档或无法识别的扫描件）";
            return new FailureDiagnosis(false, msg, msg, summary);
        }
        if (failure instanceof IllegalArgumentException) {
            String msg = "文档格式不受支持或文件已损坏";
            return new FailureDiagnosis(false, msg, msg, summary);
        }
        return new FailureDiagnosis(
                true,
                "处理失败，请检查源文件、Embedding 和数据库服务",
                null,
                summary
        );
    }

    record FailureDiagnosis(
            boolean retryable,
            String taskErrorMessage,
            String documentErrorMessage,
            String logSummary
    ) {
    }
}
