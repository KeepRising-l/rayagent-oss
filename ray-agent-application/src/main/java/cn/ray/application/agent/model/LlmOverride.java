package cn.ray.application.agent.model;

/**
 * BYOK：一次对话请求里用户自带的对话模型覆写（url/key/模型名）。
 * 正常请求中三项均已校验为非空；保留 modelOrDefault 供独立服务测试与兼容调用使用。
 */
public record LlmOverride(String baseUrl, String apiKey, String model) {

    public String modelOrDefault(String defaultModel) {
        return model != null && !model.isBlank() ? model : defaultModel;
    }
}
