package cn.ray.agent.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Tavily 联网搜索客户端（纯 JDK HttpClient 直调，去掉原项目冗余的双源熔断包装器）。
 */
@Slf4j
@Component
public class TavilyClient {

    @Value("${search.tavily.url:https://api.tavily.com/search}")
    private String apiUrl;

    @Value("${search.tavily.key:${search.tavily.api-key:}}")
    private String apiKey;

    @Value("${search.tavily.max-results:5}")
    private int defaultMaxResults;

    @Value("${search.tavily.timeout-seconds:8}")
    private int timeoutSeconds;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private final ObjectMapper objectMapper = new ObjectMapper();

    public record SearchHit(String title, String url, String content, double score) {}

    public List<SearchHit> search(String query, int maxResults) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("未配置 Tavily API Key（TAVILY_API_KEY）");
        }
        int limit = maxResults > 0 ? Math.min(maxResults, 5) : defaultMaxResults;
        try {
            String body = objectMapper.writeValueAsString(Map.of(
                    "query", query.trim(),
                    "max_results", limit,
                    "search_depth", "basic"
            ));
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(apiUrl.trim()))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + apiKey.trim())
                    .timeout(Duration.ofSeconds(Math.max(1, timeoutSeconds)))
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) {
                throw new IllegalStateException("Tavily HTTP " + response.statusCode());
            }
            JsonNode results = objectMapper.readTree(response.body()).path("results");
            List<SearchHit> hits = new ArrayList<>();
            if (results.isArray()) {
                for (JsonNode item : results) {
                    hits.add(new SearchHit(
                            item.path("title").asText(""),
                            item.path("url").asText(""),
                            item.path("content").asText(""),
                            item.path("score").asDouble(0.0)
                    ));
                }
            }
            log.info("[Tavily] 搜索完成 query={} hits={}", query, hits.size());
            return hits;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("搜索被中断", e);
        } catch (Exception e) {
            throw new IllegalStateException("联网搜索失败: " + e.getMessage(), e);
        }
    }
}
