package cn.ray.runtime.infrastructure.adapter.port.llm;

import cn.ray.application.identity.port.LlmProbePort;
import cn.ray.application.security.OutboundUrlPolicy;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * 对话模型连通性探测：POST {base}/chat/completions，max_tokens=1。
 * baseUrl 兼容三种写法：……/v1、……/v1/、……/v1/chat/completions（拼装规则见 {@link LlmEndpoint}）。
 */
@Component
public class LlmProbeAdapter implements LlmProbePort {

    @Value("${llm.allow-private-endpoints:false}")
    private boolean allowPrivateEndpoints;

    @Value("${llm.allowed-hosts:}")
    private String allowedHosts;

    @Value("${llm.allowed-ports:}")
    private String allowedPorts;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Override
    public ProbeResult probe(String baseUrl, String apiKey, String model) {
        if (baseUrl == null || baseUrl.isBlank()) return ProbeResult.failure("请填写 API URL");
        if (apiKey == null || apiKey.isBlank()) return ProbeResult.failure("请填写 API Key");
        if (model == null || model.isBlank()) return ProbeResult.failure("请填写模型名");
        String url;
        try {
            url = LlmEndpoint.chatCompletions(
                    OutboundUrlPolicy.requireAllowed(baseUrl, allowPrivateEndpoints, allowedHosts, allowedPorts));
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
                    .header("Authorization", "Bearer " + apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .timeout(Duration.ofSeconds(15))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) {
                String name = "";
                try {
                    JsonNode json = objectMapper.readTree(response.body());
                    name = json.at("/model").asText("");
                } catch (Exception ignored) {
                }
                return ProbeResult.success("连接成功" + (name.isBlank() ? "" : "（模型 " + name + "）"));
            }
            if (response.statusCode() == 401 || response.statusCode() == 403) {
                return ProbeResult.failure("API Key 无效或无权限（HTTP " + response.statusCode() + "）");
            }
            return ProbeResult.failure("服务端返回 HTTP " + response.statusCode() + "，请检查 URL 是否正确");
        } catch (java.net.http.HttpTimeoutException e) {
            return ProbeResult.failure("连接超时（15 秒），请检查 URL 与网络");
        } catch (Exception e) {
            return ProbeResult.failure("无法连接，请检查 URL 与网络");
        }
    }

    @Override
    public ModelsResult models(String baseUrl, String apiKey) {
        if (baseUrl == null || baseUrl.isBlank()) return ModelsResult.failure("请填写 API URL");
        if (apiKey == null || apiKey.isBlank()) return ModelsResult.failure("请填写 API Key");
        String url;
        try {
            url = LlmEndpoint.models(
                    OutboundUrlPolicy.requireAllowed(baseUrl, allowPrivateEndpoints, allowedHosts, allowedPorts));
        } catch (IllegalArgumentException e) {
            return ModelsResult.failure(e.getMessage());
        }
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Authorization", "Bearer " + apiKey)
                    .timeout(Duration.ofSeconds(15))
                    .GET()
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                return ModelsResult.failure("拉取模型列表失败（HTTP " + response.statusCode() + "）");
            }
            JsonNode ids = objectMapper.readTree(response.body()).at("/data");
            java.util.List<String> models = new java.util.ArrayList<>();
            if (ids.isArray()) {
                for (JsonNode item : ids) {
                    String id = item.path("id").asText("");
                    if (!id.isBlank()) {
                        models.add(id);
                    }
                }
            }
            java.util.Collections.sort(models);
            if (models.isEmpty()) {
                return ModelsResult.failure("服务未返回模型列表，可手动填写模型名");
            }
            return ModelsResult.success(models);
        } catch (java.net.http.HttpTimeoutException e) {
            return ModelsResult.failure("拉取超时（15 秒）");
        } catch (Exception e) {
            return ModelsResult.failure("无法连接，请检查 URL 与网络");
        }
    }
}
