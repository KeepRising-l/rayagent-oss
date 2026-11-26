package cn.ray.runtime.infrastructure.adapter.port.llm;

/**
 * OpenAI 兼容服务的端点拼装。
 *
 * <p>用户在设置页填的是 <b>base URL</b>（厂商预设给的就是 base URL，各家路径规则还不一样：
 * 硅基流动 {@code /v1}、GLM {@code /api/paas/v4}、DeepSeek 干脆是根路径），
 * 而真正要打的是 {@code {base}/chat/completions} 与 {@code {base}/models}。
 *
 * <p>为什么要抽出来：这套拼装原先只写在「测试连通性」用的 {@link LlmProbeAdapter} 里，
 * 于是出现「设置页点测试能过、一发消息就 404」——对话链路（{@link MiMoModelAdapter}）
 * 当时是原样使用 base URL 当完整 URL。两条链路必须共用同一套归一化。
 */
final class LlmEndpoint {

    private LlmEndpoint() {
    }

    /**
     * 归一化到 …/chat/completions：只在结尾补后缀。
     * 不假设路径以 /v1 结尾——GLM（/api/paas/v4）、DeepSeek（根路径）等厂商写法各不相同。
     */
    static String chatCompletions(String baseUrl) {
        String url = trimTrailingSlashes(baseUrl);
        return url.endsWith("/chat/completions") ? url : url + "/chat/completions";
    }

    /** {base}/models：与 chat 同前缀规则（GLM /api/paas/v4 → /api/paas/v4/models）。 */
    static String models(String baseUrl) {
        String url = trimTrailingSlashes(baseUrl);
        if (url.endsWith("/chat/completions")) {
            return url.substring(0, url.length() - "/chat/completions".length()) + "/models";
        }
        return url + "/models";
    }

    private static String trimTrailingSlashes(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalArgumentException("请先配置模型服务 API URL");
        }
        return baseUrl.trim().replaceAll("/+$", "");
    }
}
