package cn.ray.agent.controller;

import cn.ray.agent.common.AuthInterceptor;
import cn.ray.agent.common.BizException;
import cn.ray.agent.common.PageResult;
import cn.ray.agent.common.Result;
import cn.ray.agent.entity.DocumentEntity;
import cn.ray.agent.entity.IngestionTaskEntity;
import cn.ray.agent.mapper.DocumentChunkMapper;
import cn.ray.agent.mapper.DocumentMapper;
import cn.ray.agent.mapper.IngestionTaskMapper;
import cn.ray.agent.service.kb.ingestion.IngestionService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@RestController
@RequestMapping("/api/kb")
@RequiredArgsConstructor
public class KbController {

    private static final Set<String> SUPPORTED_EXT = Set.of("pdf", "docx", "txt", "md", "markdown");

    private final IngestionService ingestionService;
    private final DocumentMapper documentMapper;
    private final DocumentChunkMapper chunkMapper;
    private final IngestionTaskMapper taskMapper;

    @Value("${kb.max-file-size:20971520}")
    private long maxFileSize;

    @Value("${kb.max-documents-per-user:20}")
    private int maxDocumentsPerUser;

    @PostMapping("/upload")
    public Result<IngestionService.SubmitResult> upload(@RequestParam("file") MultipartFile file,
                                                        @RequestParam(value = "tag", required = false) String tag,
                                                        @RequestParam(value = "overwrite", defaultValue = "false") boolean overwrite,
                                                        HttpServletRequest http) throws Exception {
        long userId = AuthInterceptor.currentUserId(http);
        if (file == null || file.isEmpty()) {
            throw new BizException(400, "上传文件不能为空");
        }
        if (file.getSize() > maxFileSize) {
            throw new BizException(400, "文件大小超出上限（最大 20MB）");
        }
        String fileName = file.getOriginalFilename();
        String ext = extractExt(fileName);
        if (!SUPPORTED_EXT.contains(ext)) {
            throw new BizException(400, "不支持的文件格式，仅支持 pdf / docx / txt / md");
        }

        String title = stripExt(fileName);
        DocumentEntity existing = documentMapper.findByUserIdAndTitle(userId, title);
        Long overwriteId = null;
        if (existing != null) {
            if (!overwrite) {
                throw new BizException(409, "已存在同名文档，如需覆盖请传 overwrite=true");
            }
            overwriteId = existing.getId();
        } else if (documentMapper.countActiveByUserId(userId) >= maxDocumentsPerUser) {
            throw new BizException(400, "知识库文档数量已达上限");
        }

        String cleanTag = (tag == null || tag.isBlank()) ? title : tag.trim();
        try (InputStream in = file.getInputStream()) {
            return Result.success(ingestionService.submitUpload(fileName, title, in, userId, cleanTag, overwriteId));
        }
    }

    @GetMapping("/ingestion-tasks/{taskId}")
    public Result<IngestionTaskEntity> getTask(@PathVariable String taskId, HttpServletRequest http) {
        long userId = AuthInterceptor.currentUserId(http);
        return Result.success(ingestionService.getTask(taskId, userId));
    }

    @GetMapping("/documents")
    public Result<PageResult<Map<String, Object>>> list(@RequestParam(defaultValue = "1") int page,
                                                        @RequestParam(defaultValue = "10") int size,
                                                        @RequestParam(required = false) String keyword,
                                                        HttpServletRequest http) {
        long userId = AuthInterceptor.currentUserId(http);
        int safePage = Math.max(1, page);
        int safeSize = Math.min(50, Math.max(1, size));
        long total = documentMapper.countPageByUserId(userId, keyword);
        int totalPages = (int) Math.ceil((double) total / safeSize);
        List<DocumentEntity> docs = documentMapper.findPageByUserId(userId, keyword, (safePage - 1) * safeSize, safeSize);

        List<Map<String, Object>> records = docs.stream().map(doc -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", doc.getId());
            item.put("title", doc.getTitle());
            item.put("fileName", doc.getFileName());
            item.put("tag", doc.getTag());
            item.put("status", doc.getStatus());
            item.put("charCount", doc.getCharCount());
            item.put("chunkCount", chunkMapper.countByDocumentId(doc.getId()));
            item.put("errorMessage", doc.getErrorMessage());
            IngestionTaskEntity latestTask = taskMapper.findLatestByDocumentId(doc.getId(), userId);
            item.put("taskId", latestTask == null ? null : latestTask.getId());
            item.put("taskStatus", latestTask == null ? null : latestTask.getStatus());
            item.put("createdAt", doc.getCreatedAt());
            return item;
        }).toList();

        return Result.success(new PageResult<>(safePage, safeSize, total, totalPages, records));
    }

    @GetMapping("/tags")
    public Result<List<String>> tags(HttpServletRequest http) {
        long userId = AuthInterceptor.currentUserId(http);
        return Result.success(documentMapper.listDistinctTagsByUserId(userId));
    }

    @DeleteMapping("/documents/{id}")
    public Result<Boolean> delete(@PathVariable Long id, HttpServletRequest http) {
        long userId = AuthInterceptor.currentUserId(http);
        ingestionService.deleteDocument(id, userId);
        return Result.success(true);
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
