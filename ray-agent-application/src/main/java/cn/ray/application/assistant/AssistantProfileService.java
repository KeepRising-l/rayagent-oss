package cn.ray.application.assistant;

import lombok.RequiredArgsConstructor;

@RequiredArgsConstructor
public class AssistantProfileService {
    public static final int MAX_AVATAR_BYTES = 5 * 1024 * 1024;
    private final AssistantProfileRepository profiles;
    private final AssistantAvatarStore avatars;

    public AssistantProfile get(long userId) {
        var profile = profiles.find(userId);
        return profile == null ? AssistantProfile.defaults() : profile;
    }
    public AssistantProfile rename(long userId, String name) {
        String value = name == null ? "" : name.strip();
        if (value.isEmpty() || value.codePointCount(0, value.length()) > 30
                || value.codePoints().anyMatch(c -> Character.isISOControl(c) || c == '<' || c == '>')) {
            throw new IllegalArgumentException("AI名字需为1至30个字符，不能包含换行或尖括号");
        }
        profiles.saveName(userId, value);
        return get(userId);
    }
    public AssistantProfile upload(long userId, byte[] source) {
        if (source == null || source.length == 0 || source.length > MAX_AVATAR_BYTES) {
            throw new IllegalArgumentException("请选择不超过5MB的头像图片");
        }
        String previous = get(userId).avatarId();
        String id = avatars.save(userId, source);
        try { profiles.saveAvatar(userId, id); }
        catch (RuntimeException failure) { remove(userId, id); throw failure; }
        remove(userId, previous);
        return get(userId);
    }
    public AssistantProfile resetAvatar(long userId) {
        String previous = get(userId).avatarId();
        profiles.saveAvatar(userId, null);
        remove(userId, previous);
        return get(userId);
    }
    public byte[] avatar(long userId, String id) { return avatars.read(userId, id); }
    private void remove(long userId, String id) {
        if (id != null) {
            try { avatars.delete(userId, id); }
            catch (RuntimeException ignored) { /* 清理失败不回滚已经保存的新头像。 */ }
        }
    }
}
