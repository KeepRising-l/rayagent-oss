package cn.ray.application.assistant;

/** 每个账号通用的助手显示设置，与用户自己的昵称头像分开。 */
public record AssistantProfile(String name, String avatarId) {
    public static final String DEFAULT_NAME = "RayAgent";
    public static AssistantProfile defaults() { return new AssistantProfile(DEFAULT_NAME, null); }
}
