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
import java.util.List;
import java.util.Map;

/**
 * Tavily 搜索适配器 - 实现 {@link WebSearchPort}
 *
 * <p>API：POST {url}  body: {"query","max_results","search_depth"}  header: Authorization Bearer
 * <p>响应：{"results":[{"title","url","content","score"}]}
 */
@Slf4j
@Component
public class TavilySearchAdapter implements WebSearchPort {

    @Value("${search.tavily.url:https://api.tavily.com/search}")
    private String apiUrl;

    @Value("${search.tavily.key:}")
    private String apiKey;

    @Value("${search.tavily.max-results:5}")
    private int defaultMaxResults;

    @Value("${search.tavily.request-timeout-seconds:8}")
    private int requestTimeoutSeconds = 8;

    @Autowired(required = false)
    private SystemConfigService systemConfigService;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private final ObjectMapper objectMapper = new ObjectMapper();

    public boolean isConfigured() {
        String currentKey = systemConfigService != null ? systemConfigService.getTavilyApiKey() : apiKey;
        return currentKey != null && !currentKey.isBlank();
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
        String currentUrl = systemConfigService != null ? systemConfigService.getTavilyUrl() : apiUrl;
        String currentKey = systemConfigService != null ? systemConfigService.getTavilyApiKey() : apiKey;
        int currentMaxResults = systemConfigService != null ? systemConfigService.getTavilyMaxResults() : defaultMaxResults;
        if (currentKey == null || currentKey.isBlank()) {
            throw new IllegalStateException("Tavily API key 未配置（search.tavily.key）");
        }
        int limit = maxResults > 0 ? maxResults : currentMaxResults;
        try {
            // Tavily 请求体：query 必填，max_results 控制条数，search_depth=basic 足够问答摘要
            String body = objectMapper.writeValueAsString(Map.of(
                    "query", query,
                    "max_results", limit,
                    "search_depth", "basic",
                    "include_images", includeImages,
                    "include_image_descriptions", includeImages
            ));

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(currentUrl))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + currentKey)
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .timeout(Duration.ofSeconds(Math.max(1, requestTimeoutSeconds)))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new IllegalStateException("Tavily 返回 " + response.statusCode() + ": " + response.body());
            }

            JsonNode root = objectMapper.readTree(response.body());
            JsonNode results = root.path("results");
            List<WebSearchHit> hits = new ArrayList<>();
            if (results.isArray()) {
                for (JsonNode item : results) {
                    hits.add(new WebSearchHit(
                            item.path("title").asText(""),
                            item.path("url").asText(""),
                            item.path("content").asText(""),
                            item.path("score").asDouble(0)
                    ));
                }
            }
            log.info("[Tavily] queryChars={} hits={}", query.length(), hits.size());
            var images = new ArrayList<SearchImage>();
            if (includeImages) {
                collectImages(root.path("images"), images);
                for (JsonNode item : results) collectImages(item.path("images"), images);
            }
            return new SearchResult(hits, images.stream().distinct().limit(6).toList());
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("联网搜索失败: " + e.getMessage(), e);
        }
    }

    private static void collectImages(JsonNode nodes, List<SearchImage> images) {
        if (!nodes.isArray()) return;
        for (JsonNode node : nodes) {
            String url = node.isTextual() ? node.asText() : node.path("url").asText();
            try {
                URI uri = URI.create(url);
                if (url.length() <= 2048 && !url.matches("(?s).*[\\s\\p{Cntrl}].*")
                        && uri.getHost() != null && uri.getUserInfo() == null
                        && List.of("http", "https").contains(uri.getScheme())) {
                    String description = node.path("description").asText("搜索图片");
                    if (description.isBlank()) description = "搜索图片";
                    images.add(new SearchImage(url, description.substring(0, Math.min(description.length(), 500))));
                }
            } catch (IllegalArgumentException ignored) { /* 忽略无效地址。 */ }
        }
    }
}
