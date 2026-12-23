package cn.ray.agent.client;

import cn.ray.agent.common.BizException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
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
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 文本向量化（Embedding）客户端：默认调用 BAAI/bge-m3 输出 1024 维归一化浮点向量。
 *
 * 为什么要按 MAX_BATCH_SIZE=32 分批调用而不是逐条调？
 * 一篇长文档切出 120 个分块，如果逐条发 HTTP 请求需要 120 次公网握手（耗时十几秒且极易触发 429 限流）；
 * 32 条一批只需 4 次请求，吞吐提升近 10 倍。
 */
@Slf4j
@Component
public class EmbeddingClient {

    private static final int MAX_BATCH_SIZE = 32;
    public static final int DEFAULT_DIM = 1024;
    private static final Set<String> HASH_STOPWORDS = Set.of(
            "的", "了", "是", "在", "和", "与", "或", "也", "就", "都", "而", "及", "等",
            "我", "你", "他", "她", "它", "们", "这", "那", "有", "没", "不", "很", "会",
            "要", "能", "可", "被", "把", "从", "对", "为", "以", "于", "之", "其", "并",
            "什", "么", "怎", "如", "何", "哪", "些", "个", "吗", "呢", "吧", "啊", "请", "问",
            "a", "an", "the", "and", "or", "but", "of", "to", "in", "on", "at", "for",
            "is", "are", "was", "were", "be", "been", "being", "do", "does", "did",
            "this", "that", "it", "its", "as", "by", "with", "from", "not", "no"
    );

    /**
     * 查询向量缓存接缝：由业务侧（如 QueryEmbeddingCache）实现，避免 client 包反向依赖 service 包。
     */
    public interface EmbeddingCache {
        float[] get(String model, String text);
        void put(String model, String text, float[] vector);
    }

    private final String apiUrl;
    private final String apiKey;
    private final String model;
    private final boolean localFallback;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final EmbeddingCache queryEmbeddingCache;

    @Autowired
    public EmbeddingClient(
            @Value("${embedding.api-url:${embedding.api.url:https://api.siliconflow.cn/v1/embeddings}}") String apiUrl,
            @Value("${embedding.api-key:${embedding.api.key:}}") String apiKey,
            @Value("${embedding.model:BAAI/bge-m3}") String model,
            @Value("${embedding.local-fallback:false}") boolean localFallback,
            ObjectProvider<EmbeddingCache> cacheProvider) {
        this(apiUrl, apiKey, model, localFallback, cacheProvider == null ? null : cacheProvider.getIfAvailable());
    }

    public EmbeddingClient(String apiUrl,
                           String apiKey,
                           String model,
                           boolean localFallback,
                           EmbeddingCache queryEmbeddingCache) {
        this.apiUrl = apiUrl;
        this.apiKey = apiKey;
        this.model = model;
        this.localFallback = localFallback;
        this.queryEmbeddingCache = queryEmbeddingCache;
    }

    public float[] embed(String text) {
        String normalized = text == null ? "" : text;
        if (queryEmbeddingCache != null && !normalized.isBlank()) {
            float[] cached = queryEmbeddingCache.get(model, normalized);
            if (cached != null) {
                return cached;
            }
        }
        List<float[]> list = embedBatch(List.of(normalized));
        float[] vec = list.get(0);
        if (queryEmbeddingCache != null && !normalized.isBlank() && vec != null) {
            queryEmbeddingCache.put(model, normalized, vec);
        }
        return vec;
    }

    public List<float[]> embedBatch(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }
        if (apiKey == null || apiKey.isBlank()) {
            if (localFallback) {
                return texts.stream().map(EmbeddingClient::localFeatureHashVector).toList();
            }
            throw new BizException(400, "未配置向量模型密钥 SILICONFLOW_API_KEY");
        }

        List<float[]> allVectors = new ArrayList<>(texts.size());
        for (int start = 0; start < texts.size(); start += MAX_BATCH_SIZE) {
            int end = Math.min(start + MAX_BATCH_SIZE, texts.size());
            List<String> slice = texts.subList(start, end);
            try {
                allVectors.addAll(requestBatchRemote(slice));
            } catch (Exception e) {
                if (localFallback) {
                    log.warn("[Embedding] 远端调用失败，已降级使用本地特征哈希向量: {}", e.getMessage());
                    slice.forEach(t -> allVectors.add(localFeatureHashVector(t)));
                } else {
                    throw new BizException(502, "向量化服务调用失败: " + e.getMessage());
                }
            }
        }
        return allVectors;
    }

    private List<float[]> requestBatchRemote(List<String> batchTexts) throws Exception {
        String body = objectMapper.writeValueAsString(Map.of(
                "model", model.trim(),
                "input", batchTexts
        ));
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(apiUrl.trim()))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey.trim())
                .timeout(Duration.ofSeconds(30))
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() != 200) {
            throw new IllegalStateException("HTTP " + response.statusCode() + ": " + response.body());
        }
        JsonNode root = objectMapper.readTree(response.body());
        JsonNode dataNode = root.path("data");
        List<float[]> vectors = new ArrayList<>(batchTexts.size());
        if (dataNode.isArray() && !dataNode.isEmpty()) {
            // OpenAI / SiliconFlow 标准格式：{"data": [{"index": 0, "embedding": [...]}]}
            float[][] ordered = new float[batchTexts.size()][];
            for (JsonNode item : dataNode) {
                int idx = item.path("index").asInt(0);
                ordered[idx] = parseFloatArray(item.path("embedding"));
            }
            for (float[] vec : ordered) {
                vectors.add(vec);
            }
        } else if (root.path("embeddings").isArray()) {
            // 兼容本地 Ollama 格式：{"embeddings": [[...]]}
            for (JsonNode arr : root.path("embeddings")) {
                vectors.add(parseFloatArray(arr));
            }
        } else {
            throw new IllegalStateException("无法识别的 Embedding 响应结构");
        }
        return vectors;
    }

    private static float[] parseFloatArray(JsonNode arrayNode) {
        float[] vec = new float[arrayNode.size()];
        for (int i = 0; i < vec.length; i++) {
            vec[i] = (float) arrayNode.get(i).asDouble();
        }
        return vec;
    }

    /**
     * 确定性本地特征哈希 L2 归一化向量（支持离线无网环境运行评测与单测，不反向依赖业务分词器）。
     */
    public static float[] localFeatureHashVector(String text) {
        float[] vec = new float[DEFAULT_DIM];
        List<String> tokens = extractHashTokens(text);
        for (int i = 0; i < tokens.size(); i++) {
            String gram = tokens.get(i);
            addHashFeature(vec, gram, 1.0f);
            if (i + 1 < tokens.size()) {
                addHashFeature(vec, gram + "_" + tokens.get(i + 1), 1.4f);
            }
        }
        double normSq = 0.0;
        for (float v : vec) {
            normSq += (double) v * v;
        }
        if (normSq > 1e-9) {
            float invNorm = (float) (1.0 / Math.sqrt(normSq));
            for (int i = 0; i < vec.length; i++) {
                vec[i] *= invNorm;
            }
        } else {
            vec[0] = 1.0f;
        }
        return vec;
    }

    private static List<String> extractHashTokens(String text) {
        List<String> tokens = new ArrayList<>();
        if (text == null || text.isBlank()) {
            return tokens;
        }
        int len = text.length();
        int i = 0;
        while (i < len) {
            char c = text.charAt(i);
            if ((c >= 0x4E00 && c <= 0x9FFF) || (c >= 0x3400 && c <= 0x4DBF)) {
                String ch = String.valueOf(c);
                if (!HASH_STOPWORDS.contains(ch)) {
                    tokens.add(ch);
                }
                i++;
            } else if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')) {
                int start = i;
                while (i < len) {
                    char ch = text.charAt(i);
                    if ((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9')
                            || ch == '_' || ch == '-' || ch == '.') {
                        i++;
                    } else {
                        break;
                    }
                }
                String word = text.substring(start, i)
                        .replaceAll("^[._-]+|[._-]+$", "")
                        .toLowerCase(Locale.ROOT);
                if (word.length() >= 2 && word.length() <= 80 && !HASH_STOPWORDS.contains(word)) {
                    tokens.add(word);
                }
            } else {
                i++;
            }
        }
        return tokens;
    }

    private static void addHashFeature(float[] vec, String feature, float weight) {
        int h = feature.hashCode();
        int bucket = Math.floorMod(h, DEFAULT_DIM);
        float sign = ((h >>> 16) & 1) == 0 ? 1.0f : -1.0f;
        vec[bucket] += sign * weight;
    }
}
