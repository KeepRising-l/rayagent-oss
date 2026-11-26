package cn.ray.domain.agent.model.exception;

/** 供应商失败的安全分类；不携带响应原文、请求体、URL 或凭据。 */
public final class ModelProviderException extends RuntimeException {
    private final int status;
    private final boolean contextLimit;

    public ModelProviderException(int status, boolean contextLimit) {
        super("模型服务返回 " + status + (contextLimit ? "（供应商上下文超限）" : ""));
        this.status = status;
        this.contextLimit = contextLimit;
    }

    public int status() { return status; }
    public boolean contextLimit() { return contextLimit; }

    public String userFacingMessage() {
        if (contextLimit) {
            return "模型供应商提示上下文超限，请缩短本轮内容或检查该模型的实际上下文配置。";
        }
        return formatStatusMessage(status);
    }

    public static String formatStatusMessage(int status) {
        return switch (status) {
            case 401 -> "模型服务认证失败（HTTP 401）：API Key 无效或与 API URL 不匹配，请到「设置 → 模型服务」检查。";
            case 403 -> "模型服务拒绝访问（HTTP 403）：当前 API Key 没有权限调用该模型。";
            case 404 -> "模型服务地址或模型不存在（HTTP 404）：请检查 API URL 与模型名。";
            case 429 -> "模型服务请求过于频繁（HTTP 429），请稍后重试或检查账户额度。";
            default -> status >= 500
                    ? "模型服务暂时不可用（HTTP " + status + "），请稍后重试。"
                    : "模型服务请求失败（HTTP " + status + "），请检查模型服务配置。";
        };
    }

    public static ModelProviderException find(Throwable error) {
        for (int depth = 0; error != null && depth < 16; depth++, error = error.getCause()) {
            if (error instanceof ModelProviderException provider) return provider;
        }
        return null;
    }
}
