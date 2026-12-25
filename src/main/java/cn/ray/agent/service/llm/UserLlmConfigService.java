package cn.ray.agent.service.llm;

import cn.ray.agent.client.LlmRuntimeContext;
import cn.ray.agent.common.BizException;
import cn.ray.agent.common.OutboundUrlPolicy;
import cn.ray.agent.common.SecretCipher;
import cn.ray.agent.entity.SysUser;
import cn.ray.agent.mapper.UserMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 用户自带对话模型（BYOK）配置：读写 sys_user.llm_* 三列（API Key 用 AES-GCM 加密存储）。
 * 用户没配个人模型时，对话链路回退到环境变量里的平台默认模型。
 */
@Slf4j
@Service
public class UserLlmConfigService {

    private final UserMapper userMapper;
    private final SecretCipher secretCipher;
    private final boolean allowPrivateEndpoints;
    private final String allowedHosts;
    private final String allowedPorts;
    private final String defaultBaseUrl;
    private final String defaultApiKey;
    private final String defaultModel;

    public UserLlmConfigService(UserMapper userMapper,
                                SecretCipher secretCipher,
                                @Value("${llm.allow-private-endpoints:false}") boolean allowPrivateEndpoints,
                                @Value("${llm.allowed-hosts:}") String allowedHosts,
                                @Value("${llm.allowed-ports:}") String allowedPorts,
                                @Value("${llm.base-url:}") String defaultBaseUrl,
                                @Value("${llm.api-key:}") String defaultApiKey,
                                @Value("${llm.model:}") String defaultModel) {
        this.userMapper = userMapper;
        this.secretCipher = secretCipher;
        this.allowPrivateEndpoints = allowPrivateEndpoints;
        this.allowedHosts = allowedHosts;
        this.allowedPorts = allowedPorts;
        this.defaultBaseUrl = defaultBaseUrl;
        this.defaultApiKey = defaultApiKey;
        this.defaultModel = defaultModel;
    }

    public record LlmConfig(String baseUrl, String apiKey, String model) {
        public boolean complete() {
            return hasText(baseUrl) && hasText(apiKey) && hasText(model);
        }
    }

    /** 读取并解密用户个人配置（可能不完整，key 解密失败时为 null） */
    public LlmConfig raw(Long userId) {
        SysUser user = userMapper.findLlmConfigById(userId);
        if (user == null) {
            return null;
        }
        return new LlmConfig(user.getLlmBaseUrl(),
                secretCipher.decryptQuietly(user.getLlmApiKey()),
                user.getLlmModel());
    }

    /** 对话/复盘链路用：用户配置完整时返回覆盖对象，否则返回 null 走平台默认 */
    public LlmRuntimeContext.Override resolveOverride(Long userId) {
        if (userId == null) {
            return null;
        }
        LlmConfig config = raw(userId);
        if (config == null || !config.complete()) {
            return null;
        }
        return new LlmRuntimeContext.Override(config.baseUrl().trim(), config.apiKey().trim(), config.model().trim());
    }

    /** 保存个人模型配置；reset=true 清空；apiKey 留空表示沿用已存 key */
    public void save(Long userId, String baseUrl, String apiKey, String model, boolean reset) {
        if (reset) {
            userMapper.updateLlmConfig(userId, null, null, null);
            return;
        }
        String rawUrl = baseUrl == null ? "" : baseUrl.trim();
        if (rawUrl.isEmpty()) {
            throw new BizException(400, "请填写 API URL");
        }
        String url = OutboundUrlPolicy.requireAllowed(
                rawUrl, allowPrivateEndpoints, allowedHosts, allowedPorts);
        String trimmedKey = apiKey == null ? "" : apiKey.trim();
        String effectiveKey;
        if (trimmedKey.isEmpty()) {
            LlmConfig saved = raw(userId);
            if (saved == null || !hasText(saved.apiKey())) {
                throw new BizException(400, "请填写 API Key");
            }
            effectiveKey = saved.apiKey();
        } else {
            if (!secretCipher.isConfigured()) {
                throw new BizException(400, "服务端未配置加密密钥（APP_CRYPTO_SECRET），无法保存新的 API Key");
            }
            effectiveKey = secretCipher.encrypt(trimmedKey);
        }
        String trimmedModel = model == null ? "" : model.trim();
        if (trimmedModel.isEmpty()) {
            throw new BizException(400, "请填写模型名");
        }
        userMapper.updateLlmConfig(userId, url, effectiveKey, trimmedModel);
    }

    /** 设置页视图：key 只回脱敏值 */
    public Map<String, Object> view(Long userId) {
        LlmConfig config = raw(userId);
        boolean personalConfigured = config != null && config.complete();
        LlmConfig systemDefault = systemDefault();
        boolean systemDefaultAvailable = systemDefault.complete();

        Map<String, Object> view = new LinkedHashMap<>();
        view.put("configured", personalConfigured || systemDefaultAvailable);
        view.put("baseUrl", personalConfigured ? config.baseUrl() : null);
        view.put("model", config == null ? null : config.model());
        view.put("apiKeyMasked", maskKey(config == null ? null : config.apiKey()));
        view.put("personalConfigured", personalConfigured);
        view.put("systemDefaultAvailable", systemDefaultAvailable);
        view.put("usingSystemDefault", !personalConfigured && systemDefaultAvailable);
        if (!personalConfigured && systemDefaultAvailable) {
            view.put("systemDefaultModel", systemDefault.model());
        }
        return view;
    }

    /** 平台默认模型（来自环境变量 LLM_API_URL / LLM_API_KEY / LLM_MODEL） */
    public LlmConfig systemDefault() {
        return new LlmConfig(defaultBaseUrl, defaultApiKey, defaultModel);
    }

    static String maskKey(String key) {
        if (key == null || key.isBlank()) {
            return null;
        }
        String trimmed = key.trim();
        if (trimmed.length() <= 8) {
            return "****";
        }
        return trimmed.substring(0, 5) + "****" + trimmed.substring(trimmed.length() - 4);
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
