package cn.ray.runtime.trigger.http.kb;

import cn.ray.application.kb.model.DocumentChunkEntity;
import cn.ray.application.kb.model.DocumentEntity;
import cn.ray.application.kb.port.DocumentChunkRepository;
import cn.ray.application.kb.port.DocumentRepository;
import cn.ray.application.kb.service.DocumentIngestService;
import cn.ray.application.kb.ingestion.IngestionService;
import cn.ray.application.kb.ingestion.IngestionTask;
import cn.ray.application.tag.TagService;
import cn.ray.runtime.trigger.http.common.auth.AuthAttributes;
import cn.ray.domain.types.enums.DocumentStatus;
import cn.ray.domain.types.exception.BizException;
import cn.ray.domain.types.result.PageResult;
import cn.ray.domain.types.result.Result;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.Optional;

/**
 * 知识库控制器 - 文档上传、列表、删除、标签与权重配置
 */
@Slf4j
@RestController
@RequestMapping("/api/kb")
@RequiredArgsConstructor
public class KbController {

    private final IngestionService ingestionService;
    private final DocumentRepository<DocumentEntity> documentRepository;
    private final DocumentChunkRepository<DocumentChunkEntity> chunkRepository;
    private final TagService tagService;

    // 配置项（可从 application.yml 读取）
    @Value("${kb.max-file-size:20971520}")  // 默认 20MB
    private long maxFileSize;

    @Value("${kb.max-documents-per-user:20}")  // 默认 20 篇
    private int maxDocumentsPerUser;

    // 支持的文件扩展名
    private static final List<String> SUPPORTED_EXTENSIONS = List.of("pdf", "docx", "txt", "md", "markdown");

    @PostMapping("/upload")
    public Result<DocumentIngestService.IngestResult> upload(@RequestParam("file") MultipartFile file,
                                                             @RequestParam(value = "userId", defaultValue = "1") Long userId,
                                                             @RequestParam(value = "tag", required = false) String tag,
                                                             @RequestParam(value = "overwrite", defaultValue = "false") boolean overwrite,
                                                             jakarta.servlet.http.HttpServletRequest http) {
        long uid = AuthAttributes.currentUserId(http, userId);
        try {
            if (file.isEmpty()) return Result.fail("文件为空");
            if (tag != null && tag.trim().length() > 50) return Result.fail(400, "标签不能超过 50 个字符");
            Optional<DocumentEntity> existing = validateFileUpload(file, uid, overwrite);

            log.info("[Kb] 收到上传：file={}, size={}, userId={}, tag={}, overwrite={}",
                    file.getOriginalFilename(), file.getSize(), uid, tag, overwrite);

            try (java.io.InputStream in = file.getInputStream()) {
                IngestionTask.Accepted accepted = ingestionService.submit(file.getOriginalFilename(), in,
                        uid, tag, existing.map(DocumentEntity::getId).orElse(null));
                return Result.success(new DocumentIngestService.IngestResult(accepted.documentId(), 0,
                        accepted.taskId(), accepted.documentVersion()));
            }

        } catch (BizException e) {
            log.warn("[Kb] 上传失败：userId={}, error={}", uid, e.getMessage());
            return Result.fail(e.getCode(), e.getMessage());
        } catch (Exception e) {
            log.error("[Kb] 上传异常：userId={}", uid, e);
            return Result.fail("上传失败，请稍后重试");
        }
    }

    @GetMapping("/ingestion-tasks/{taskId}")
    public Result<IngestionTask.View> task(@PathVariable java.util.UUID taskId,
            @RequestParam(value = "userId", defaultValue = "1") Long userId,
            jakarta.servlet.http.HttpServletRequest http) {
        return Result.success(ingestionService.get(taskId, AuthAttributes.currentUserId(http, userId)));
    }

    @PostMapping("/ingestion-tasks/{taskId}/retry")
    public Result<IngestionTask.View> retryTask(@PathVariable java.util.UUID taskId,
            @RequestParam(value = "userId", defaultValue = "1") Long userId,
            jakarta.servlet.http.HttpServletRequest http) {
        return Result.success(ingestionService.retry(taskId, AuthAttributes.currentUserId(http, userId)));
    }

    private Optional<DocumentEntity> validateFileUpload(MultipartFile file, Long userId, boolean overwrite) {
        if (file.getSize() > maxFileSize) {
            throw new BizException(400, String.format("文件大小超过限制 (%d MB)", maxFileSize / 1024 / 1024));
        }

        String fileName = file.getOriginalFilename();
        if (fileName == null || fileName.isBlank() || fileName.length() > 255) {
            throw new BizException(400, "文件名为空或超过 255 个字符");
        }
        String extension = getFileExtension(fileName);
        if (!SUPPORTED_EXTENSIONS.contains(extension.toLowerCase())) {
            throw new BizException(400, String.format("不支持的文件格式：%s，支持 %s",
                    extension, String.join(", ", SUPPORTED_EXTENSIONS)));
        }

        Optional<DocumentEntity> existingDocOpt = documentRepository.findByUserIdAndTitle(
                userId, extractFileNameWithoutExt(fileName));

        if (existingDocOpt.isPresent() && !Boolean.TRUE.equals(existingDocOpt.get().getIsDeleted())) {
            if (!overwrite) {
                throw new BizException(409, "已存在同名文档，确认覆盖请带 overwrite=true 重新上传");
            }
            return existingDocOpt;
        }

        long currentCount = documentRepository.countByUserIdAndStatusNot(userId, DocumentStatus.FAILED);
        if (currentCount >= maxDocumentsPerUser && existingDocOpt.isEmpty()) {
            throw new BizException(400, String.format("您的知识库已满 (%d/%d 篇)，请先删除旧文档后再上传",
                    currentCount, maxDocumentsPerUser));
        }
        return Optional.empty();
    }

    private String getFileExtension(String fileName) {
        if (fileName == null || !fileName.contains(".")) {
            return "";
        }
        int lastDotIndex = fileName.lastIndexOf('.');
        return fileName.substring(lastDotIndex + 1);
    }

    private String extractFileNameWithoutExt(String fileName) {
        int lastDotIndex = fileName.lastIndexOf('.');
        return lastDotIndex > 0 ? fileName.substring(0, lastDotIndex) : fileName;
    }

    @GetMapping("/documents")
    public Result<PageResult<Map<String, Object>>> list(
            @RequestParam(value = "userId", defaultValue = "1") Long userId,
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "size", defaultValue = "10") int size,
            @RequestParam(value = "keyword", required = false) String keyword,
            @RequestParam(value = "sortBy", defaultValue = "created_at") String sortBy,
            @RequestParam(value = "order", defaultValue = "desc") String order,
            jakarta.servlet.http.HttpServletRequest http) {
        long uid = AuthAttributes.currentUserId(http, userId);

        if (page < 1) {
            throw new BizException(400, "页码不能小于 1");
        }
        if (size < 1 || size > 50) {
            throw new BizException(400, "每页大小必须在 1~50 之间");
        }
        if (!"asc".equalsIgnoreCase(order) && !"desc".equalsIgnoreCase(order)) {
            throw new BizException(400, "排序方向必须是 asc 或 desc");
        }

        String kw = (keyword == null || keyword.isBlank()) ? null : keyword.trim();
        long total = documentRepository.countByUserId(uid, kw);
        int totalPages = (int) Math.ceil((double) total / size);
        int offset = (page - 1) * size;

        List<DocumentEntity> pageDocs = documentRepository.findPageByUserId(
                uid, kw, sortBy, order, offset, size);

        List<Long> docIds = pageDocs.stream().map(DocumentEntity::getId).toList();
        Map<Long, Long> chunkCounts = chunkRepository.countByDocumentIds(docIds);
        Map<Long, IngestionTask.View> latestTasks = ingestionService.latest(docIds, uid).stream()
                .collect(Collectors.toMap(IngestionTask.View::documentId, task -> task));

        List<Map<String, Object>> pageData = pageDocs.stream()
                .map(doc -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("id", doc.getId());
                    item.put("title", doc.getTitle());
                    item.put("fileName", doc.getFileName());
                    item.put("tag", doc.getTag());
                    item.put("docWeight", doc.getDocWeight() == null ? 1.0 : doc.getDocWeight());
                    item.put("docType", doc.getDocType() == null ? "PLAIN_TEXT" : doc.getDocType());
                    item.put("status", doc.getStatus());
                    IngestionTask.View task = latestTasks.get(doc.getId());
                    item.put("taskId", task == null ? null : task.taskId());
                    item.put("taskStatus", task == null ? null : task.status());
                    item.put("taskAttempts", task == null ? 0 : task.attempts());
                    item.put("processing", task == null
                            ? doc.getProcessingStartedAt() != null && doc.getProcessingFinishedAt() == null
                            : List.of(IngestionTask.Status.PENDING, IngestionTask.Status.PUBLISHED,
                                    IngestionTask.Status.PROCESSING).contains(task.status()));
                    item.put("processingStartedAt", doc.getProcessingStartedAt() == null
                            ? null : doc.getProcessingStartedAt().toString());
                    item.put("processingFinishedAt", doc.getProcessingFinishedAt() == null
                            ? null : doc.getProcessingFinishedAt().toString());
                    item.put("errorMessage", doc.getErrorMessage());
                    item.put("chunkCount", chunkCounts.getOrDefault(doc.getId(), 0L));
                    item.put("charCount", doc.getCharCount() == null ? 0 : doc.getCharCount());
                    item.put("createdAt", doc.getCreatedAt() == null ? null : doc.getCreatedAt().toString());
                    return item;
                })
                .collect(Collectors.toList());

        PageResult<Map<String, Object>> pageResult = new PageResult<>(
                page,
                size,
                total,
                totalPages,
                pageData
        );

        return Result.success(pageResult);
    }

    @DeleteMapping("/documents/{id}")
    public Result<Map<String, Object>> delete(@PathVariable Long id,
                                  @RequestParam(value = "userId", defaultValue = "1") Long userId,
                                  jakarta.servlet.http.HttpServletRequest http) {
        long uid = AuthAttributes.currentUserId(http, userId);
        Optional<DocumentEntity> docOpt = documentRepository.findById(id);
        if (docOpt.isEmpty()) {
            return Result.fail(404, "文档不存在");
        }

        DocumentEntity doc = docOpt.get();

        if (!doc.getUserId().equals(uid)) {
            return Result.fail(403, "无权删除此文档");
        }

        if (doc.getIsDeleted()) {
            return Result.fail(400, "文档已被删除");
        }

        try {
            int deletedChunks = ingestionService.deleteDocument(id, uid);
            log.info("[Kb] 已删除 {} 个向量分块，文档已软删除：id={}, title={}",
                    deletedChunks, id, doc.getTitle());

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("success", true);
            result.put("documentId", id);
            result.put("deletedChunks", deletedChunks);
            result.put("message", "文档已删除");

            return Result.success(result);

        } catch (Exception e) {
            log.error("[Kb] 删除文档失败：id={}", id, e);
            return Result.fail("删除失败，请稍后重试");
        }
    }

    /**
     * 文档详情（供来源卡片跳转原文 + 高亮 chunk + 展示自适应分块类型与章节面包屑）
     */
    @GetMapping("/documents/{id}/chunks")
    public Result<Map<String, Object>> documentChunks(@PathVariable Long id,
                                                      @RequestParam(value = "userId", defaultValue = "1") Long userId,
                                                      jakarta.servlet.http.HttpServletRequest http) {
        long uid = AuthAttributes.currentUserId(http, userId);
        Optional<DocumentEntity> docOpt = documentRepository.findById(id);
        if (docOpt.isEmpty()) {
            return Result.fail(404, "文档不存在");
        }
        DocumentEntity doc = docOpt.get();
        if (!doc.getUserId().equals(uid)) {
            return Result.fail(403, "无权访问");
        }
        var chunks = chunkRepository.findByDocumentId(id).stream()
                .sorted(java.util.Comparator.comparingInt(DocumentChunkEntity::getChunkIndex))
                .map(c -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("chunkId", c.getId());
                    m.put("chunkIndex", c.getChunkIndex());
                    m.put("content", c.getContent());
                    m.put("chunkType", c.getChunkType() == null ? "paragraph" : c.getChunkType());
                    m.put("startOffset", c.getStartOffset() == null ? 0 : c.getStartOffset());
                    m.put("endOffset", c.getEndOffset() == null ? 0 : c.getEndOffset());
                    m.put("metadata", c.getMetadata());
                    return m;
                })
                .toList();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("documentId", doc.getId());
        result.put("title", doc.getTitle());
        result.put("fileName", doc.getFileName());
        result.put("tag", doc.getTag());
        result.put("docWeight", doc.getDocWeight() == null ? 1.0 : doc.getDocWeight());
        result.put("docType", doc.getDocType() == null ? "PLAIN_TEXT" : doc.getDocType());
        result.put("chunks", chunks);
        return Result.success(result);
    }

    @PutMapping("/documents/{id}/tag")
    public Result<Boolean> updateTag(@PathVariable Long id,
                                     @RequestParam(value = "userId", defaultValue = "1") Long userId,
                                     @RequestBody Map<String, String> body,
                                     jakarta.servlet.http.HttpServletRequest http) {
        long uid = AuthAttributes.currentUserId(http, userId);
        Optional<DocumentEntity> docOpt = documentRepository.findById(id);
        if (docOpt.isEmpty()) {
            return Result.fail(404, "文档不存在");
        }
        DocumentEntity doc = docOpt.get();
        if (!doc.getUserId().equals(uid)) {
            return Result.fail(403, "无权修改此文档");
        }
        String tag = body.get("tag");
        if (tag == null || tag.isBlank()) {
            return Result.fail(400, "标签不能为空");
        }
        if (tag.trim().length() > 50) return Result.fail(400, "标签不能超过 50 个字符");
        return Result.success(documentRepository.updateTag(id, uid, tag.trim()));
    }

    /**
     * 更新文档标题与重要度权重（docWeight: 0.5 ~ 2.0，供 ChunkReranker 加权排序）
     */
    @PutMapping("/documents/{id}/meta")
    public Result<Map<String, Object>> updateMeta(@PathVariable Long id,
                                                  @RequestParam(value = "userId", defaultValue = "1") Long userId,
                                                  @RequestBody Map<String, Object> body,
                                                  jakarta.servlet.http.HttpServletRequest http) {
        long uid = AuthAttributes.currentUserId(http, userId);
        Optional<DocumentEntity> docOpt = documentRepository.findById(id);
        if (docOpt.isEmpty()) {
            return Result.fail(404, "文档不存在");
        }
        DocumentEntity doc = docOpt.get();
        if (!doc.getUserId().equals(uid)) {
            return Result.fail(403, "无权修改此文档");
        }

        String newTitle = null;
        if (body != null && body.get("title") != null) {
            String rawTitle = String.valueOf(body.get("title")).trim();
            if (rawTitle.isEmpty() || rawTitle.length() > 200) {
                return Result.fail(400, "文档标题需在 1~200 个字符之间");
            }
            newTitle = rawTitle;
        }

        Double newWeight = null;
        if (body != null && body.get("docWeight") != null) {
            try {
                double w = Double.parseDouble(String.valueOf(body.get("docWeight")));
                if (!Double.isFinite(w) || w < 0.5 || w > 2.0) {
                    return Result.fail(400, "文档权重需在 0.5 ~ 2.0 之间");
                }
                newWeight = Math.round(w * 100.0) / 100.0;
            } catch (NumberFormatException e) {
                return Result.fail(400, "文档权重格式不合法");
            }
        }

        String newTag = null;
        if (body != null && body.get("tag") != null) {
            String rawTag = String.valueOf(body.get("tag")).trim();
            if (!rawTag.isEmpty()) {
                if (rawTag.length() > 50) {
                    return Result.fail(400, "标签不能超过 50 个字符");
                }
                newTag = rawTag;
                documentRepository.updateTag(id, uid, newTag);
            }
        }

        if (newTitle == null && newWeight == null && newTag == null) {
            return Result.fail(400, "请至少提供标题、权重或标签中的一项");
        }
        if (newTitle != null || newWeight != null) {
            documentRepository.updateMeta(id, uid, newTitle, newWeight);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", id);
        result.put("title", newTitle != null ? newTitle : doc.getTitle());
        result.put("tag", newTag != null ? newTag : doc.getTag());
        result.put("docWeight", newWeight != null ? newWeight : (doc.getDocWeight() == null ? 1.0 : doc.getDocWeight()));
        return Result.success(result);
    }

    /**
     * 获取文档解析后的完整文本（供全文预览/导出及 OCR 提取校验）
     */
    @GetMapping("/documents/{id}/full-text")
    public Result<Map<String, Object>> documentFullText(@PathVariable Long id,
                                                        @RequestParam(value = "userId", defaultValue = "1") Long userId,
                                                        jakarta.servlet.http.HttpServletRequest http) {
        long uid = AuthAttributes.currentUserId(http, userId);
        Optional<DocumentEntity> docOpt = documentRepository.findById(id);
        if (docOpt.isEmpty()) {
            return Result.fail(404, "文档不存在");
        }
        DocumentEntity doc = docOpt.get();
        if (!doc.getUserId().equals(uid)) {
            return Result.fail(403, "无权访问");
        }
        String fullText = doc.getFullText();
        if (fullText == null || fullText.isBlank()) {
            fullText = chunkRepository.findByDocumentId(id).stream()
                    .sorted(java.util.Comparator.comparingInt(DocumentChunkEntity::getChunkIndex))
                    .map(DocumentChunkEntity::getContent)
                    .filter(java.util.Objects::nonNull)
                    .collect(Collectors.joining("\n\n"));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("documentId", doc.getId());
        result.put("title", doc.getTitle());
        result.put("fileName", doc.getFileName());
        result.put("tag", doc.getTag());
        result.put("docWeight", doc.getDocWeight() == null ? 1.0 : doc.getDocWeight());
        result.put("charCount", fullText == null ? 0 : fullText.length());
        result.put("fullText", fullText == null ? "" : fullText);
        return Result.success(result);
    }

    @GetMapping("/tags")
    public Result<List<Map<String, Object>>> listTags(@RequestParam(value = "userId", defaultValue = "1") Long userId,
                                                      jakarta.servlet.http.HttpServletRequest http) {
        return Result.success(tagService.listTags(AuthAttributes.currentUserId(http, userId)));
    }

    @PostMapping("/tags/merge")
    public Result<Boolean> mergeTags(@RequestParam(value = "userId", defaultValue = "1") Long userId,
                                     @RequestBody Map<String, Object> body,
                                     jakarta.servlet.http.HttpServletRequest http) {
        long uid = AuthAttributes.currentUserId(http, userId);
        Object group = body.get("group");
        Object names = body.get("names");
        if (group == null || String.valueOf(group).isBlank()) {
            return Result.fail(400, "缺少 group");
        }
        List<String> nameList = new java.util.ArrayList<>();
        if (names instanceof List<?> list) {
            for (Object o : list) {
                if (o != null) {
                    nameList.add(String.valueOf(o));
                }
            }
        }
        tagService.mergeAliases(uid, String.valueOf(group), nameList);
        return Result.success(true);
    }

    @PatchMapping("/documents/{id}/restore")
    public Result<Boolean> restore(@PathVariable Long id,
                                   @RequestParam(value = "userId", defaultValue = "1") Long userId,
                                   jakarta.servlet.http.HttpServletRequest http) {
        long uid = AuthAttributes.currentUserId(http, userId);
        // 1. 检查文档是否存在（含软删记录）
        Optional<DocumentEntity> docOpt = documentRepository.findByIdIncludingDeleted(id)
                .or(() -> documentRepository.findById(id));
        if (docOpt.isEmpty()) {
            return Result.fail(404, "文档不存在");
        }

        DocumentEntity doc = docOpt.get();

        // 2. 权限校验
        if (!doc.getUserId().equals(uid)) {
            return Result.fail(403, "无权恢复此文档");
        }
            
        // 3. 检查是否已删除或处于失败可恢复态
        if (!Boolean.TRUE.equals(doc.getIsDeleted()) && !"FAILED".equalsIgnoreCase(doc.getStatus())) {
            return Result.fail(400, "文档未被删除，无需恢复");
        }
        if (Boolean.TRUE.equals(doc.getIsDeleted())) {
            long currentCount = documentRepository.countByUserIdAndStatusNot(uid, DocumentStatus.FAILED);
            if (currentCount >= maxDocumentsPerUser) {
                return Result.fail(400, String.format("您的知识库已满 (%d/%d 篇)，无法恢复文档",
                        currentCount, maxDocumentsPerUser));
            }
        }

        // 3.1 分块已不存在时优先尝试从持久化源文件自动重建入库任务；源文件也不存在时才拒绝
        if (chunkRepository.countByDocumentId(id) == 0) {
            if (ingestionService.restoreFromSourceIfAvailable(id, uid)) {
                log.info("[Kb] 文档已通过源文件重建入库任务并恢复：id={}, title={}", id, doc.getTitle());
                return Result.success(true);
            }
            return Result.fail(400, "该文档的分块数据已不存在，无法恢复，请重新上传");
        }

        try {
            documentRepository.restoreById(id);
            log.info("[Kb] 文档已恢复：id={}, title={}", id, doc.getTitle());
            return Result.success(true);
        } catch (BizException e) {
            log.warn("[Kb] 恢复文档业务拒绝：id={}, error={}", id, e.getMessage());
            return Result.fail(e.getCode(), e.getMessage());
        } catch (Exception e) {
            log.error("[Kb] 恢复文档失败：id={}", id, e);
            return Result.fail("恢复失败，请稍后重试");
        }
    }
}
