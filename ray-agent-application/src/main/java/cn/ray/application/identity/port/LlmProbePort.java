package cn.ray.application.identity.port;

/**
 * 对话模型连通性探测端口（BYOK 设置页「测试连接」）
 */
public interface LlmProbePort {

    /**
     * 用给定的 url/key/model 发一次真实小请求（max_tokens=1）验证连通性
     *
     * @param baseUrl API Base URL（允许 /v1 或 /v1/chat/completions 结尾）
     * @return ok=true 时 message 为可展示的成功描述；false 时为失败原因
     */
    ProbeResult probe(String baseUrl, String apiKey, String model);

    record ProbeResult(boolean ok, String message) {
        public static ProbeResult success(String message) { return new ProbeResult(true, message); }
        public static ProbeResult failure(String message) { return new ProbeResult(false, message); }
    }

    /**
     * 拉取该服务可用的模型列表（GET {base}/models）；失败时 ok=false，message 给原因
     */
    ModelsResult models(String baseUrl, String apiKey);

    record ModelsResult(boolean ok, java.util.List<String> models, String message) {
        public static ModelsResult success(java.util.List<String> models) {
            return new ModelsResult(true, models, "共 " + models.size() + " 个模型");
        }
        public static ModelsResult failure(String message) {
            return new ModelsResult(false, java.util.List.of(), message);
        }
    }
}
