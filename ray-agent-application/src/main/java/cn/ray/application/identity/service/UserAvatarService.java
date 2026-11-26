package cn.ray.application.identity.service;

import cn.ray.application.assistant.AssistantAvatarStore;
import cn.ray.application.assistant.AssistantProfileService;
import cn.ray.application.identity.port.UserRepository;
import cn.ray.domain.identity.model.SysUser;
import lombok.RequiredArgsConstructor;
import java.util.Set;

/** 用户头像与AI头像分别保存；数据库只记录服务器生成的头像标识。 */
@RequiredArgsConstructor
public class UserAvatarService {
    public static final int MAX_AVATAR_BYTES = AssistantProfileService.MAX_AVATAR_BYTES;
    public static final Set<String> ALLOWED_PRESETS = Set.of("a1","a2","a3","a4","a5","a6","a7","a8");
    private static final String PREFIX = "custom:";
    private final UserRepository users;
    private final AssistantAvatarStore avatars;

    private SysUser current(long userId) {
        return users.findById(userId).orElseThrow(() -> new IllegalArgumentException("账号不存在，请重新登录"));
    }
    public synchronized SysUser upload(long userId, byte[] source) {
        if (source == null || source.length == 0 || source.length > MAX_AVATAR_BYTES)
            throw new IllegalArgumentException("请选择不超过5MB的头像图片");
        String previous = current(userId).getAvatar();
        String id = avatars.save(userId, source);
        try { users.updateProfile(userId, null, PREFIX + id); }
        catch (RuntimeException error) { remove(userId, PREFIX + id); throw error; }
        remove(userId, previous);
        return current(userId);
    }
    public synchronized SysUser selectPreset(long userId, String preset) {
        if (!ALLOWED_PRESETS.contains(preset == null ? "" : preset)) throw new IllegalArgumentException("请选择已有的预设头像");
        String previous = current(userId).getAvatar();
        users.updateProfile(userId, null, preset);
        remove(userId, previous);
        return current(userId);
    }
    public byte[] image(long userId, String id) {
        if (!((PREFIX + id).equals(current(userId).getAvatar()))) throw new IllegalArgumentException("头像不存在或无权访问");
        return avatars.read(userId, id);
    }
    private void remove(long userId, String value) {
        if (value == null || !value.startsWith(PREFIX)) return;
        try { avatars.delete(userId, value.substring(PREFIX.length())); }
        catch (RuntimeException ignored) { /* 清理失败不影响已保存的头像。 */ }
    }
}
