package cn.ray.application.admin.service;

import cn.ray.application.admin.port.AdminQueryPort;
import cn.ray.application.security.SecretCipher;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 系统级服务密钥与 Agent 工具运行时配置中心。
 *
 * <p>读取优先级：管理端动态配置（sys_config 表） &gt; 环境变量 / application-local.yml 默认配置。
 * 敏感 API Key 在落库时通过 {@link SecretCipher} 加密存储，接口只回显脱敏值。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SystemConfigService {

    public static final String KEY_EMBEDDING_URL = "embedding.api.url";
    public static final String KEY_EMBEDDING_KEY = "embedding.api.key";
    public static final String KEY_EMBEDDING_MODEL = "embedding.model";

    public static final String KEY_SEARCH_URL = "search.tavily.url";
    public static final String KEY_SEARCH_KEY = "search.tavily.key";
    public static final String KEY_SEARCH_MAX_RESULTS = "search.tavily.max-results";

    public static final String KEY_DEFAULT_LLM_URL = "llm.default.base-url";
    public static final String KEY_DEFAULT_LLM_KEY = "llm.default.api-key";
    public static final String KEY_DEFAULT_LLM_MODEL = "llm.default.model";

    public static final Set<String> KNOWN_TOOLS = Set.of("web_search", "rag_search", "memory_save");

    private final AdminQueryPort adminQueryPort;
    private final SecretCipher secretCipher;

    @Value("${embedding.api.url:${embedding.api-url:https://api.siliconflow.cn/v1/embeddings}}")
    private String defaultEmbeddingUrl = "https://api.siliconflow.cn/v1/embeddings";

    @Value("${embedding.api.key:${embedding.api-key:}}")
    private String defaultEmbeddingKey = "";

    @Value("${embedding.model:BAAI/bge-m3}")
    private String defaultEmbeddingModel = "BAAI/bge-m3";

    @Value("${search.tavily.url:https://api.tavily.com/search}")
    private String defaultTavilyUrl = "https://api.tavily.com/search";

    @Value("${search.tavily.key:}")
    private String defaultTavilyKey = "";

    @Value("${search.tavily.max-results:5}")
    private int defaultTavilyMaxResults = 5;

    @Value("${llm.api.url:}")
    private String defaultChatLlmUrl = "";

    @Value("${llm.api.key:}")
    private String defaultChatLlmKey = "";

    @Value("${llm.model:}")
    private String defaultChatLlmModel = "";

    /** 平台默认模型与用户 BYOK 共用同一出站策略，保存前就拦截内网/非白名单地址 */
    @Value("${llm.allow-private-endpoints:false}")
    private boolean allowPrivateLlmEndpoints;

    @Value("${llm.allowed-hosts:}")
    private String allowedLlmHosts = "";

    @Value("${llm.allowed-ports:}")
    private String allowedLlmPorts = "";

    private final Map<String, String> overrides = new ConcurrentHashMap<>();
    private volatile boolean loaded = false;
    private volatile long lastLoadAttemptAt = 0L;

    // ─────────────────────────── 运行时读取（供 Adapter / Controller 实时调用） ───────────────────────────

    public String getEmbeddingApiUrl() {
        ensureLoaded();
        String val = overrides.get(KEY_EMBEDDING_URL);
        return hasText(val) ? val.trim() : (defaultEmbeddingUrl == null ? "" : defaultEmbeddingUrl.trim());
    }

    public String getEmbeddingApiKey() {
        ensureLoaded();
        if (overrides.containsKey(KEY_EMBEDDING_KEY)) {
            String decrypted = decryptSafe(overrides.get(KEY_EMBEDDING_KEY));
            if (hasText(decrypted)) {
                return decrypted.trim();
            }
        }
        return defaultEmbeddingKey == null ? "" : defaultEmbeddingKey.trim();
    }

    public String getEmbeddingModel() {
        ensureLoaded();
        String val = overrides.get(KEY_EMBEDDING_MODEL);
        return hasText(val) ? val.trim() : (defaultEmbeddingModel == null ? "BAAI/bge-m3" : defaultEmbeddingModel.trim());
    }

    public String getTavilyUrl() {
        ensureLoaded();
        String val = overrides.get(KEY_SEARCH_URL);
        return hasText(val) ? val.trim() : (defaultTavilyUrl == null ? "https://api.tavily.com/search" : defaultTavilyUrl.trim());
    }

    public String getTavilyApiKey() {
        ensureLoaded();
        if (overrides.containsKey(KEY_SEARCH_KEY)) {
            String decrypted = decryptSafe(overrides.get(KEY_SEARCH_KEY));
            if (hasText(decrypted)) {
                return decrypted.trim();
            }
        }
        return defaultTavilyKey == null ? "" : defaultTavilyKey.trim();
    }

    public int getTavilyMaxResults() {
        ensureLoaded();
        String val = overrides.get(KEY_SEARCH_MAX_RESULTS);
        if (hasText(val)) {
            try {
                int parsed = Integer.parseInt(val.trim());
                if (parsed >= 1 && parsed <= 10) return parsed;
            } catch (NumberFormatException ignored) {
            }
        }
        return defaultTavilyMaxResults > 0 ? defaultTavilyMaxResults : 5;
    }

    public String getDefaultLlmBaseUrl() {
        ensureLoaded();
        String val = overrides.get(KEY_DEFAULT_LLM_URL);
        return hasText(val) ? val.trim() : (defaultChatLlmUrl == null ? "" : defaultChatLlmUrl.trim());
    }

    public String getDefaultLlmApiKey() {
        ensureLoaded();
        if (overrides.containsKey(KEY_DEFAULT_LLM_KEY)) {
            String decrypted = decryptSafe(overrides.get(KEY_DEFAULT_LLM_KEY));
            if (hasText(decrypted)) {
                return decrypted.trim();
            }
        }
        return defaultChatLlmKey == null ? "" : defaultChatLlmKey.trim();
    }

    public String getDefaultLlmModel() {
        ensureLoaded();
        String val = overrides.get(KEY_DEFAULT_LLM_MODEL);
        return hasText(val) ? val.trim() : (defaultChatLlmModel == null ? "" : defaultChatLlmModel.trim());
    }

    public boolean hasConfiguredDefaultLlm() {
        return hasText(getDefaultLlmBaseUrl()) && hasText(getDefaultLlmApiKey()) && hasText(getDefaultLlmModel());
    }

    public boolean isToolEnabled(String toolName) {
        if (toolName == null || toolName.isBlank()) return true;
        ensureLoaded();
        String val = overrides.get(toolKey(toolName.trim()));
        if (!hasText(val)) return true;
        return !"false".equalsIgnoreCase(val.trim());
    }

    // ─────────────────────────── 管理端视图与在线更新 ───────────────────────────

    public Map<String, Object> getServicesAndToolsView() {
        ensureLoaded();

        Map<String, Object> embedding = new LinkedHashMap<>();
        String embUrl = getEmbeddingApiUrl();
        String embKey = getEmbeddingApiKey();
        String embModel = getEmbeddingModel();
        boolean embReady = hasText(embKey) || isLocalEndpoint(embUrl);
        embedding.put("url", embUrl);
        embedding.put("model", embModel);
        embedding.put("apiKeyMasked", maskKey(embKey));
        embedding.put("configured", embReady);
        embedding.put("source", resolveSource(
                hasAnyOverride(KEY_EMBEDDING_URL, KEY_EMBEDDING_KEY, KEY_EMBEDDING_MODEL),
                embReady));

        Map<String, Object> search = new LinkedHashMap<>();
        String searchUrl = getTavilyUrl();
        String searchKey = getTavilyApiKey();
        int searchMax = getTavilyMaxResults();
        boolean searchReady = hasText(searchKey);
        search.put("url", searchUrl);
        search.put("maxResults", searchMax);
        search.put("apiKeyMasked", maskKey(searchKey));
        search.put("configured", searchReady);
        search.put("source", resolveSource(
                hasAnyOverride(KEY_SEARCH_URL, KEY_SEARCH_KEY, KEY_SEARCH_MAX_RESULTS),
                searchReady));

        Map<String, Object> llm = new LinkedHashMap<>();
        String llmUrl = getDefaultLlmBaseUrl();
        String llmKey = getDefaultLlmApiKey();
        String llmModel = getDefaultLlmModel();
        boolean llmReady = hasText(llmUrl) && hasText(llmKey) && hasText(llmModel);
        llm.put("baseUrl", llmUrl);
        llm.put("model", llmModel);
        llm.put("apiKeyMasked", maskKey(llmKey));
        llm.put("configured", llmReady);
        llm.put("source", resolveSource(
                hasAnyOverride(KEY_DEFAULT_LLM_URL, KEY_DEFAULT_LLM_KEY, KEY_DEFAULT_LLM_MODEL),
                llmReady));

        Map<String, Object> services = new LinkedHashMap<>();
        services.put("embedding", embedding);
        services.put("search", search);
        services.put("llm", llm);

        List<Map<String, Object>> tools = List.of(
                buildToolView(
                        "web_search",
                        "联网搜索 (Tavily Web Search)",
                        "智能问答 / ReAct 循环",
                        "搜索并核实互联网公开信息，支持网页标题、URL、正文摘要与配图检索，自动生成来源引用卡片。",
                        isToolEnabled("web_search"),
                        searchReady,
                        "search",
                        "依赖联网搜索服务 (Tavily API Key)",
                        List.of("query: 搜索关键词（必填，≤512字符）", "includeImages: 是否同时检索相关配图（默认 false）", "numResults: 返回结果条数（1~5，默认 5）")
                ),
                buildToolView(
                        "rag_search",
                        "知识库混合检索 (PGVector + BM25)",
                        "知识库问答 / 模拟面试 / 单篇精读",
                        "对用户知识库分片执行 1024 维向量余弦相似度与 BM25 关键词双路召回，经 RRF 融合排序后注入回答上下文。",
                        isToolEnabled("rag_search"),
                        embReady,
                        "embedding",
                        "依赖向量大模型服务 (Embedding API Key)",
                        List.of("query: 检索查询文本（必填）", "topK: 召回分片数量（1~20，默认 5）", "scopeTag: 作用域过滤（ALL / 标签 / 单文档）")
                ),
                buildToolView(
                        "memory_save",
                        "长期记忆写入 (Agent Memory)",
                        "智能问答（「请记住…」指令授权触发）",
                        "保存用户在当前请求中明确要求记住的偏好与背景信息，向量化后持久化至 agent_memory 表供跨会话召回。",
                        isToolEnabled("memory_save"),
                        embReady,
                        "embedding",
                        "依赖向量大模型服务 (Embedding API Key)",
                        List.of("content: 用户在当前对话中明确授权记住的原文（必填）")
                )
        );

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("services", services);
        result.put("tools", tools);
        return result;
    }

    public Map<String, Object> updateServiceConfig(String service, Map<String, Object> body) {
        ensureLoaded();
        if (service == null) {
            throw new IllegalArgumentException("未知的服务类型");
        }
        boolean reset = body != null && Boolean.TRUE.equals(body.get("reset"));
        Map<String, String> toSave = new LinkedHashMap<>();

        switch (service.trim().toLowerCase()) {
            case "embedding" -> {
                if (reset) {
                    toSave.put(KEY_EMBEDDING_URL, null);
                    toSave.put(KEY_EMBEDDING_KEY, null);
                    toSave.put(KEY_EMBEDDING_MODEL, null);
                } else {
                    String url = trimOrNull(body == null ? null : body.get("url"));
                    String model = trimOrNull(body == null ? null : body.get("model"));
                    String apiKey = trimOrNull(body == null ? null : body.get("apiKey"));
                    if (hasText(url)) {
                        validateHttpUrl(url, "向量服务 URL");
                        toSave.put(KEY_EMBEDDING_URL, url);
                    }
                    if (hasText(model)) {
                        toSave.put(KEY_EMBEDDING_MODEL, model);
                    }
                    if (hasText(apiKey)) {
                        toSave.put(KEY_EMBEDDING_KEY, encryptSafe(apiKey));
                    }
                    if (toSave.isEmpty()) {
                        throw new IllegalArgumentException("请至少填写一项要更新的向量服务配置");
                    }
                }
            }
            case "search" -> {
                if (reset) {
                    toSave.put(KEY_SEARCH_URL, null);
                    toSave.put(KEY_SEARCH_KEY, null);
                    toSave.put(KEY_SEARCH_MAX_RESULTS, null);
                } else {
                    String url = trimOrNull(body == null ? null : body.get("url"));
                    String apiKey = trimOrNull(body == null ? null : body.get("apiKey"));
                    Object maxObj = body == null ? null : body.get("maxResults");
                    if (hasText(url)) {
                        validateHttpUrl(url, "搜索服务 URL");
                        toSave.put(KEY_SEARCH_URL, url);
                    }
                    if (maxObj != null && !String.valueOf(maxObj).isBlank()) {
                        int max = Integer.parseInt(String.valueOf(maxObj).trim());
                        if (max < 1 || max > 10) {
                            throw new IllegalArgumentException("默认返回条数需在 1 ~ 10 之间");
                        }
                        toSave.put(KEY_SEARCH_MAX_RESULTS, String.valueOf(max));
                    }
                    if (hasText(apiKey)) {
                        toSave.put(KEY_SEARCH_KEY, encryptSafe(apiKey));
                    }
                    if (toSave.isEmpty()) {
                        throw new IllegalArgumentException("请至少填写一项要更新的搜索服务配置");
                    }
                }
            }
            case "llm" -> {
                if (reset) {
                    toSave.put(KEY_DEFAULT_LLM_URL, null);
                    toSave.put(KEY_DEFAULT_LLM_KEY, null);
                    toSave.put(KEY_DEFAULT_LLM_MODEL, null);
                } else {
                    String baseUrl = trimOrNull(body == null ? null : body.get("baseUrl"));
                    String model = trimOrNull(body == null ? null : body.get("model"));
                    String apiKey = trimOrNull(body == null ? null : body.get("apiKey"));
                    if (hasText(baseUrl)) {
                        validateHttpUrl(baseUrl, "默认对话模型 Base URL");
                        baseUrl = cn.ray.application.security.OutboundUrlPolicy.requireAllowed(
                                baseUrl, allowPrivateLlmEndpoints, allowedLlmHosts, allowedLlmPorts);
                        toSave.put(KEY_DEFAULT_LLM_URL, baseUrl);
                    }
                    if (hasText(model)) {
                        toSave.put(KEY_DEFAULT_LLM_MODEL, model);
                    }
                    if (hasText(apiKey)) {
                        toSave.put(KEY_DEFAULT_LLM_KEY, encryptSafe(apiKey));
                    }
                    if (toSave.isEmpty()) {
                        throw new IllegalArgumentException("请至少填写一项要更新的默认对话模型配置");
                    }
                }
            }
            default -> throw new IllegalArgumentException("不支持的服务类型: " + service);
        }

        adminQueryPort.saveSystemConfigs(toSave);
        applyToCache(toSave);
        return getServicesAndToolsView();
    }

    public Map<String, Object> updateToolStatus(String toolName, boolean enabled) {
        if (toolName == null || !KNOWN_TOOLS.contains(toolName.trim())) {
            throw new IllegalArgumentException("未知的工具名称: " + toolName);
        }
        ensureLoaded();
        String key = toolKey(toolName.trim());
        String val = String.valueOf(enabled);
        Map<String, String> entry = Map.of(key, val);
        adminQueryPort.saveSystemConfigs(entry);
        overrides.put(key, val);
        return getServicesAndToolsView();
    }

    // ─────────────────────────── 内部辅助 ───────────────────────────

    private void ensureLoaded() {
        if (loaded) return;
        long now = System.currentTimeMillis();
        if (now - lastLoadAttemptAt < 5_000L) return;
        synchronized (this) {
            if (loaded) return;
            lastLoadAttemptAt = System.currentTimeMillis();
            try {
                Map<String, String> dbConfigs = adminQueryPort.loadSystemConfigs();
                if (dbConfigs != null) {
                    overrides.clear();
                    overrides.putAll(dbConfigs);
                }
                loaded = true;
            } catch (Exception e) {
                log.debug("[SystemConfig] 延迟加载系统配置未就绪（将回退默认配置）: {}", e.getMessage());
            }
        }
    }

    private void applyToCache(Map<String, String> changes) {
        for (Map.Entry<String, String> entry : changes.entrySet()) {
            if (entry.getValue() == null) {
                overrides.remove(entry.getKey());
            } else {
                overrides.put(entry.getKey(), entry.getValue());
            }
        }
        loaded = true;
    }

    private String encryptSafe(String plainText) {
        if (!hasText(plainText)) return "";
        if (secretCipher != null && secretCipher.isConfigured()) {
            return secretCipher.encrypt(plainText.trim());
        }
        // 与用户 BYOK 保持一致：未配置加密密钥时拒绝保存，不再退化为明文落库
        throw new IllegalArgumentException("服务端未配置加密密钥（APP_CRYPTO_SECRET），无法保存 API Key");
    }

    private String decryptSafe(String cipherOrPlain) {
        if (!hasText(cipherOrPlain)) return "";
        try {
            if (secretCipher != null) {
                return secretCipher.decrypt(cipherOrPlain);
            }
        } catch (Exception e) {
            log.warn("[SystemConfig] 解密系统配置密钥失败: {}", e.getMessage());
        }
        return cipherOrPlain;
    }

    private boolean hasAnyOverride(String... keys) {
        for (String k : keys) {
            if (hasText(overrides.get(k))) return true;
        }
        return false;
    }

    private static String resolveSource(boolean hasOverride, boolean ready) {
        if (hasOverride) return "OVERRIDE";
        return ready ? "DEFAULT" : "UNCONFIGURED";
    }

    private static Map<String, Object> buildToolView(
            String name, String label, String scene, String description,
            boolean enabled, boolean ready, String dependencyService, String dependencyLabel,
            List<String> parameters) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("label", label);
        m.put("scene", scene);
        m.put("description", description);
        m.put("enabled", enabled);
        m.put("ready", ready);
        m.put("dependencyService", dependencyService);
        m.put("dependencyLabel", dependencyLabel);
        m.put("parameters", parameters);
        return m;
    }

    private static void validateHttpUrl(String rawUrl, String label) {
        try {
            URI uri = URI.create(rawUrl.trim());
            String scheme = uri.getScheme();
            if (uri.getHost() == null || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) {
                throw new IllegalArgumentException(label + " 必须是合法的 http/https 地址");
            }
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(label + " 格式不合法: " + rawUrl);
        }
    }

    private static boolean isLocalEndpoint(String rawUrl) {
        if (!hasText(rawUrl)) return false;
        try {
            URI uri = URI.create(rawUrl.trim());
            String host = uri.getHost();
            return "localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host);
        } catch (Exception e) {
            return false;
        }
    }

    private static String maskKey(String key) {
        if (!hasText(key)) return null;
        String trimmed = key.trim();
        if (trimmed.length() <= 8) return "****";
        return trimmed.substring(0, 5) + "****" + trimmed.substring(trimmed.length() - 4);
    }

    private static String toolKey(String toolName) {
        return "tool." + toolName + ".enabled";
    }

    private static String trimOrNull(Object value) {
        if (value == null) return null;
        String s = String.valueOf(value).trim();
        return s.isEmpty() ? null : s;
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
