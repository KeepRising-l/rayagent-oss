package cn.ray.application.assistant;

/** 实现负责校验图片内容、规范化并保存，读取必须同时提供所属用户。 */
public interface AssistantAvatarStore {
    String save(long userId, byte[] source);
    byte[] read(long userId, String id);
    void delete(long userId, String id);
}
