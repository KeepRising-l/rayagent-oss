package cn.ray.runtime.infrastructure.adapter.port.search;

import cn.ray.application.admin.service.SystemConfigService;
import cn.ray.domain.agent.adapter.port.WebSearchPort;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 博查（Bocha）联网搜索适配器 - 作为 {@link WebSearchPort} 备用兜底源
 *
 * <p>API：POST {url}  body: {"query","summary":true,"count","freshness"}  header: Authorization Bearer
 * <p>响应：{"code":200,"data":{"webPages":{"value":[{"name","url","summary","snippet"}]},"images":{"value":[{"contentUrl","thumbnailUrl","name"}]}}}
 */
@Slf4j
@Component
public class BochaSearchAdapter implements WebSearchPort {

    @Value("${search.bocha.url:https://api.bochaai.com/v1/web-search}")
    private String apiUrl = "https://api.bochaai.com/v1/web-search";

    @Value("${search.bocha.key:}")
    private String apiKey = "";

    @Value("${search.bocha.max-results:5}")
    private int defaultMaxResults = 5;

    @Value("${search.bocha.freshness:noLimit}")
    private String freshness = "noLimit";

    @Value("${search.bocha.request-timeout-seconds:8}")
    private int requestTimeoutSeconds = 8;

    @Autowired(required = false)
    private SystemConfigService systemConfigService;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private final ObjectMapper objectMapper = new ObjectMapper();

    public boolean isConfigured() {
        return apiKey != null && !apiKey.isBlank();
    }

    @Override
    public List<WebSearchHit> search(String query, int maxResults) {
        return search(query, maxResults, false).results();
    }

    @Override
    public SearchResult search(String query, int maxResults, boolean includeImages) {
        if (query == null || query.isBlank()) {
            return new SearchResult(List.of(), List.of());
        }
        if (systemConfigService != null && !systemConfigService.isToolEnabled("web_search")) {
            throw new IllegalStateException("联网搜索工具已被管理员停用");
        }
        if (!isConfigured()) {
            throw new IllegalStateException("Bocha API key 未配置（search.bocha.key）");
        }
        String currentUrl = (apiUrl == null || apiUrl.isBlank())
                ? "https://api.bochaai.com/v1/web-search" : apiUrl.trim();
        String currentFreshness = (freshness == null || freshness.isBlank()) ? "noLimit" : freshness.trim();
        int limit = maxResults > 0 ? maxResults : Math.max(1, defaultMaxResults);
        limit = Math.max(1, Math.min(50, limit));

        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("query", query);
            payload.put("summary", true);
            payload.put("count", limit);
            payload.put("freshness", currentFreshness);

            String body = objectMapper.writeValueAsString(payload);
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(currentUrl))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + apiKey.trim())
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .timeout(Duration.ofSeconds(Math.max(1, requestTimeoutSeconds)))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new IllegalStateException("Bocha 返回 " + response.statusCode() + ": " + truncateBody(response.body()));
            }

            JsonNode root = objectMapper.readTree(response.body());
            if (root.has("code") && root.path("code").asInt(200) != 200) {
                int code = root.path("code").asInt();
                throw new IllegalStateException("Bocha 返回业务错误 " + code + ": " + truncateBody(root.path("msg").asText("")));
            }

            JsonNode dataNode = root.path("data");
            JsonNode pages = dataNode.path("webPages").path("value");
            List<WebSearchHit> hits = new ArrayList<>();
            if (pages.isArray()) {
                for (JsonNode item : pages) {
                    String summary = item.path("summary").asText("");
                    String snippet = item.path("snippet").asText("");
                    String content = !summary.isBlank() ? summary : snippet;
                    hits.add(new WebSearchHit(
                            item.path("name").asText(""),
                            item.path("url").asText(""),
                            content,
                            0.0
                    ));
                }
            }
            log.info("[Bocha] queryChars={} hits={}", query.length(), hits.size());

            List<SearchImage> images = new ArrayList<>();
            if (includeImages) {
                collectImages(dataNode.path("images").path("value"), images);
            }
            return new SearchResult(hits, images.stream().distinct().limit(6).toList());
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("Bocha 联网搜索失败: " + e.getMessage(), e);
        }
    }

    private static void collectImages(JsonNode nodes, List<SearchImage> images) {
        if (!nodes.isArray()) {
            return;
        }
        for (JsonNode node : nodes) {
            String url = node.isTextual() ? node.asText("") : node.path("contentUrl").asText("");
            if (url.isBlank() && !node.isTextual()) {
                url = node.path("thumbnailUrl").asText("");
            }
            if (url.isBlank()) {
                continue;
            }
            try {
                URI uri = URI.create(url);
                if (url.length() <= 2048 && !url.matches("(?s).*[\\s\\p{Cntrl}].*")
                        && uri.getHost() != null && uri.getUserInfo() == null
                        && List.of("http", "https").contains(uri.getScheme())) {
                    String description = node.path("name").asText("搜索图片");
                    if (description.isBlank()) {
                        description = "搜索图片";
                    }
                    images.add(new SearchImage(url, description.substring(0, Math.min(description.length(), 500))));
                }
            } catch (IllegalArgumentException ignored) { /* 忽略无效地址 */ }
        }
    }

    private static String truncateBody(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String singleLine = text.replaceAll("\\s+", " ").trim();
        return singleLine.length() <= 200 ? singleLine : singleLine.substring(0, 200) + "...";
    }
}
