package cn.ray.runtime.trigger.http.chat;

import cn.ray.application.attachment.ChatAttachmentService;
import cn.ray.application.attachment.ChatAttachmentStore;
import cn.ray.runtime.trigger.http.common.auth.AuthAttributes;
import cn.ray.domain.types.result.Result;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import java.nio.charset.StandardCharsets;

@RestController
@RequestMapping("/api/chat/attachments")
@RequiredArgsConstructor
public class ChatAttachmentController {
    private final ChatAttachmentService attachments;

    @PostMapping
    public Result<ChatAttachmentStore.Info> upload(@RequestParam("file") MultipartFile file, HttpServletRequest request) throws java.io.IOException {
        if (file.getSize() > ChatAttachmentService.MAX_BYTES) throw new IllegalArgumentException("每个聊天附件不能超过10MB");
        return Result.success(attachments.upload(AuthAttributes.currentUserId(request, null), file.getOriginalFilename(), file.getBytes()));
    }

    @GetMapping("/{id}")
    public ResponseEntity<byte[]> download(@PathVariable String id, HttpServletRequest request) {
        var file = attachments.read(AuthAttributes.currentUserId(request, null), id);
        var disposition = (file.info().image() ? ContentDisposition.inline() : ContentDisposition.attachment())
                .filename(file.info().name(), StandardCharsets.UTF_8).build();
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(file.info().mediaType()))
                .cacheControl(CacheControl.noStore()).header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                .header("X-Content-Type-Options", "nosniff").body(file.bytes());
    }
}
