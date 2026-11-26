package cn.ray.runtime.trigger.http.identity;

import cn.ray.application.identity.service.UserAvatarService;
import cn.ray.domain.identity.model.SysUser;
import cn.ray.runtime.trigger.http.common.auth.AuthAttributes;
import cn.ray.domain.types.result.Result;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import java.io.IOException;

@RestController
@RequestMapping("/api/account/avatar")
@RequiredArgsConstructor
public class UserAvatarController {
    private final UserAvatarService avatars;
    public record Preset(String id) {}
    public record Profile(Long userId, String username, String email, String nickname, String avatar, String role) {
        static Profile of(SysUser user) { return new Profile(user.getId(), user.getUsername(), user.getEmail(), user.getNickname(), user.getAvatar(), user.getRole()); }
    }
    @PostMapping public Result<Profile> upload(HttpServletRequest request,
            @RequestParam("file") MultipartFile file) throws IOException {
        if (file.getSize() > UserAvatarService.MAX_AVATAR_BYTES) throw new IllegalArgumentException("头像不能超过5MB");
        long uid = AuthAttributes.currentUserId(request, null);
        return Result.success(Profile.of(avatars.upload(uid, file.getBytes())));
    }
    @PutMapping public Result<Profile> preset(HttpServletRequest request,
            @RequestBody Preset body) {
        long uid = AuthAttributes.currentUserId(request, null);
        return Result.success(Profile.of(avatars.selectPreset(uid, body.id())));
    }
    @GetMapping("/{id}") public ResponseEntity<byte[]> image(HttpServletRequest request,
            @PathVariable String id) {
        long uid = AuthAttributes.currentUserId(request, null);
        return ResponseEntity.ok().contentType(MediaType.IMAGE_PNG).cacheControl(CacheControl.noStore())
                .header("X-Content-Type-Options", "nosniff").body(avatars.image(uid, id));
    }
}
