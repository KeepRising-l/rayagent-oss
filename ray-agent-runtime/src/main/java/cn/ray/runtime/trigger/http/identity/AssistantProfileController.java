package cn.ray.runtime.trigger.http.identity;

import cn.ray.application.assistant.*;
import cn.ray.runtime.trigger.http.common.auth.AuthAttributes;
import cn.ray.domain.types.result.Result;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import java.io.IOException;

@RestController
@RequestMapping("/api/account/assistant")
@RequiredArgsConstructor
public class AssistantProfileController {
    private final AssistantProfileService profiles;
    public record NameRequest(String name) {}
    @GetMapping public Result<AssistantProfile> get(HttpServletRequest request) {
        return Result.success(profiles.get(AuthAttributes.currentUserId(request, null)));
    }
    @PutMapping public Result<AssistantProfile> rename(@RequestBody NameRequest body, HttpServletRequest request) {
        return Result.success(profiles.rename(AuthAttributes.currentUserId(request, null), body.name()));
    }
    @PostMapping("/avatar") public Result<AssistantProfile> upload(@RequestParam("file") MultipartFile file, HttpServletRequest request) throws IOException {
        if (file.getSize() > AssistantProfileService.MAX_AVATAR_BYTES) throw new IllegalArgumentException("头像不能超过5MB");
        return Result.success(profiles.upload(AuthAttributes.currentUserId(request, null), file.getBytes()));
    }
    @DeleteMapping("/avatar") public Result<AssistantProfile> reset(HttpServletRequest request) {
        return Result.success(profiles.resetAvatar(AuthAttributes.currentUserId(request, null)));
    }
    @GetMapping("/avatar/{id}") public ResponseEntity<byte[]> image(@PathVariable String id, HttpServletRequest request) {
        return ResponseEntity.ok().contentType(MediaType.IMAGE_PNG).cacheControl(CacheControl.noStore())
                .header("X-Content-Type-Options", "nosniff")
                .body(profiles.avatar(AuthAttributes.currentUserId(request, null), id));
    }
}
