package cn.ray.agent.controller;

import cn.ray.agent.common.AuthInterceptor;
import cn.ray.agent.common.BizException;
import cn.ray.agent.common.PageResult;
import cn.ray.agent.common.Result;
import cn.ray.agent.entity.IngestionTaskEntity;
import cn.ray.agent.service.kb.ingestion.IngestionService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.InputStream;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/kb")
@RequiredArgsConstructor
public class KbController {

    private final IngestionService ingestionService;

    @PostMapping("/upload")
    public Result<IngestionService.SubmitResult> upload(@RequestParam("file") MultipartFile file,
                                                        @RequestParam(value = "tag", required = false) String tag,
                                                        @RequestParam(value = "overwrite", defaultValue = "false") boolean overwrite,
                                                        HttpServletRequest http) throws Exception {
        long userId = AuthInterceptor.currentUserId(http);
        if (file == null || file.isEmpty()) {
            throw new BizException(400, "上传文件不能为空");
        }
        try (InputStream in = file.getInputStream()) {
            return Result.success(ingestionService.submitUpload(
                    IngestionService.UploadRequest.fromHttp(
                            file.getOriginalFilename(), file.getSize(), in, userId, tag, overwrite)));
        }
    }

    @GetMapping("/ingestion-tasks/{taskId}")
    public Result<IngestionTaskEntity> getTask(@PathVariable String taskId, HttpServletRequest http) {
        long userId = AuthInterceptor.currentUserId(http);
        return Result.success(ingestionService.getTask(taskId, userId));
    }

    @GetMapping("/documents")
    public Result<PageResult<IngestionService.DocumentSummary>> list(@RequestParam(defaultValue = "1") int page,
                                                                     @RequestParam(defaultValue = "10") int size,
                                                                     @RequestParam(required = false) String keyword,
                                                                     HttpServletRequest http) {
        long userId = AuthInterceptor.currentUserId(http);
        return Result.success(ingestionService.listDocuments(userId, page, size, keyword));
    }

    @GetMapping("/tags")
    public Result<List<String>> tags(HttpServletRequest http) {
        long userId = AuthInterceptor.currentUserId(http);
        return Result.success(ingestionService.listTags(userId));
    }

    @GetMapping("/documents/{id}/chunks")
    public Result<IngestionService.DocumentChunksView> chunks(@PathVariable Long id, HttpServletRequest http) {
        long userId = AuthInterceptor.currentUserId(http);
        return Result.success(ingestionService.getDocumentChunks(id, userId));
    }

    @GetMapping("/documents/{id}/full-text")
    public Result<Map<String, Object>> fullText(@PathVariable Long id, HttpServletRequest http) {
        long userId = AuthInterceptor.currentUserId(http);
        return Result.success(ingestionService.getDocumentFullText(id, userId));
    }

    @DeleteMapping("/documents/{id}")
    public Result<Boolean> delete(@PathVariable Long id, HttpServletRequest http) {
        long userId = AuthInterceptor.currentUserId(http);
        ingestionService.deleteDocument(id, userId);
        return Result.success(true);
    }
}
