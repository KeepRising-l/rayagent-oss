package cn.ray.agent.service.llm;

import cn.ray.agent.client.LlmClient;
import cn.ray.agent.common.OutboundUrlPolicy;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 设置页「测试连接 / 拉取模型列表」探测客户端（不消耗真实对话 Token，测试请求 max_tokens=1）。
 */
@Service
public class LlmProbeClient {

    private final boolean allowPrivateEndpoints;
    private final String allowedHosts;
    private final String allowedPorts;
    private final String allowedModels;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();
    private final ObjectMapper objectMapper = new ObjectMapper();

    public LlmProbeClient(@Value("${llm.allow-private-endpoints:false}") boolean allowPrivateEndpoints,
                          @Value("${llm.allowed-hosts:}") String allowedHosts,
                          @Value("${llm.allowed-ports:}") String allowedPorts,
                          @Value("${llm.allowed-models:}") String allowedModels) {
        this.allowPrivateEndpoints = allowPrivateEndpoints;
        this.allowedHosts = allowedHosts;
        this.allowedPorts = allowedPorts;
        this.allowedModels = allowedModels;
    }

    public record ProbeResult(boolean ok, String message) {
        static ProbeResult success(String message) {
            return new ProbeResult(true, message);
        }

        static ProbeResult failure(String message) {
            return new ProbeResult(false, message);
        }
    }

    public record ModelsResult(boolean ok, String message, List<String> models) {
        static ModelsResult success(List<String> models) {
            return new ModelsResult(true, "success", models);
        }

        static ModelsResult failure(String message) {
            return new ModelsResult(false, message, List.of());
        }
    }

    public ProbeResult probe(String baseUrl, String apiKey, String model) {
        if (isBlank(baseUrl)) return ProbeResult.failure("请填写 API URL");
        if (isBlank(apiKey)) return ProbeResult.failure("请填写 API Key");
        if (isBlank(model)) return ProbeResult.failure("请填写模型名");
        String url;
        try {
            url = LlmClient.normalizeChatEndpoint(OutboundUrlPolicy.requireAllowed(
                    baseUrl, allowPrivateEndpoints, allowedHosts, allowedPorts));
        } catch (IllegalArgumentException e) {
            return ProbeResult.failure(e.getMessage());
        }
        String body;
        try {
            body = objectMapper.writeValueAsString(Map.of(
                    "model", model.trim(),
                    "messages", List.of(Map.of("role", "user", "content", "ping")),
                    "max_tokens", 1));
        } catch (Exception e) {
            return ProbeResult.failure("构造探测请求失败");
        }
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + apiKey.trim())
                    .timeout(Duration.ofSeconds(20))
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) {
                String name = "";
                try {
                    name = objectMapper.readTree(response.body()).at("/model").asText("");
                } catch (Exception ignored) {
                }
                return ProbeResult.success("连接成功" + (name.isBlank() ? "" : "（模型 " + name + "）"));
            }
            if (response.statusCode() == 401 || response.statusCode() == 403) {
                return ProbeResult.failure("API Key 无效或无权限（HTTP " + response.statusCode() + "）");
            }
            return ProbeResult.failure("服务端返回 HTTP " + response.statusCode() + "，请检查 URL 是否正确");
        } catch (java.net.http.HttpTimeoutException e) {
            return ProbeResult.failure("连接超时（20 秒），请检查 URL 与网络");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ProbeResult.failure("探测被中断");
        } catch (Exception e) {
            return ProbeResult.failure("无法连接，请检查 URL 与网络");
        }
    }

    public ModelsResult models(String baseUrl, String apiKey) {
        if (isBlank(baseUrl)) return ModelsResult.failure("请填写 API URL");
        if (isBlank(apiKey)) return ModelsResult.failure("请填写 API Key");
        String url;
        try {
            url = modelsEndpoint(OutboundUrlPolicy.requireAllowed(
                    baseUrl, allowPrivateEndpoints, allowedHosts, allowedPorts));
        } catch (IllegalArgumentException e) {
            return ModelsResult.failure(e.getMessage());
        }
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Authorization", "Bearer " + apiKey.trim())
                    .timeout(Duration.ofSeconds(20))
                    .GET()
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                return ModelsResult.failure("拉取模型列表失败（HTTP " + response.statusCode() + "）");
            }
            JsonNode ids = objectMapper.readTree(response.body()).at("/data");
            List<String> models = new ArrayList<>();
            if (ids.isArray()) {
                for (JsonNode item : ids) {
                    String id = item.path("id").asText("");
                    if (!id.isBlank()) {
                        models.add(id);
                    }
                }
            }
            Collections.sort(models);
            if (models.isEmpty()) {
                return ModelsResult.failure("服务未返回模型列表，可手动填写模型名");
            }
            return ModelsResult.success(applyModelWhitelist(models));
        } catch (java.net.http.HttpTimeoutException e) {
            return ModelsResult.failure("拉取超时（20 秒）");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ModelsResult.failure("拉取被中断");
        } catch (Exception e) {
            return ModelsResult.failure("无法连接，请检查 URL 与网络");
        }
    }

    static String modelsEndpoint(String baseUrl) {
        String url = baseUrl.trim().replaceAll("/+$", "");
        if (url.endsWith("/chat/completions")) {
            url = url.substring(0, url.length() - "/chat/completions".length());
        }
        return url + "/models";
    }

    /** 白名单非空时只保留名单内模型；一个都对不上时退回完整列表，避免用户看到空下拉 */
    private List<String> applyModelWhitelist(List<String> models) {
        Set<String> allowed = new LinkedHashSet<>();
        for (String item : (allowedModels == null ? "" : allowedModels).split(",")) {
            String trimmed = item.trim();
            if (!trimmed.isEmpty()) {
                allowed.add(trimmed.toLowerCase(Locale.ROOT));
            }
        }
        if (allowed.isEmpty() || models == null) {
            return models;
        }
        List<String> filtered = models.stream()
                .filter(m -> m != null && allowed.contains(m.toLowerCase(Locale.ROOT)))
                .toList();
        return filtered.isEmpty() ? models : filtered;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
