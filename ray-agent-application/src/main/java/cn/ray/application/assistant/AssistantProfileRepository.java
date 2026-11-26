package cn.ray.application.assistant;

public interface AssistantProfileRepository {
    AssistantProfile find(long userId);
    void saveName(long userId, String name);
    void saveAvatar(long userId, String avatarId);
}
