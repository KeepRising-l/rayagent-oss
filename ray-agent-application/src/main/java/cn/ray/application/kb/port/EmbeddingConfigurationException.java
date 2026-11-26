package cn.ray.application.kb.port;

/** 仅包含可展示的配置诊断，不携带密钥、请求正文或供应商原始响应。 */
public final class EmbeddingConfigurationException extends IllegalStateException {
    public EmbeddingConfigurationException(String message) {
        super(message);
    }
}
