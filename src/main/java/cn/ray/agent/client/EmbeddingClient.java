package cn.ray.agent.client;

import cn.ray.agent.common.BizException;
import cn.ray.agent.service.kb.rag.Bm25Tokenizer;
import cn.ray.agent.service.kb.rag.QueryEmbeddingCache;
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
import java.util.Map;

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

    @Value("${embedding.api-url:${embedding.api.url:https://api.siliconflow.cn/v1/embeddings}}")
    private String apiUrl;

    @Value("${embedding.api-key:${embedding.api.key:}}")
    private String apiKey;

    @Value("${embedding.model:BAAI/bge-m3}")
    private String model;

    /** 仅用于离线单测与无 Key 本地连通性校验的特征哈希向量开关（生产保持 false） */
    @Value("${embedding.local-fallback:false}")
    private boolean localFallback;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final QueryEmbeddingCache queryEmbeddingCache;

    public EmbeddingClient() {
        this((QueryEmbeddingCache) null);
    }

    @Autowired
    public EmbeddingClient(ObjectProvider<QueryEmbeddingCache> cacheProvider) {
        this(cacheProvider == null ? null : cacheProvider.getIfAvailable());
    }

    public EmbeddingClient(QueryEmbeddingCache queryEmbeddingCache) {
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
     * 转为 PostgreSQL pgvector 字面量字符串（如 "[0.123,-0.456,...]"），
     * 配合 MyBatis XML 中的 CAST(#{embeddingText} AS vector) 直接入库，零自定义 TypeHandler。
     */
    public static String toVectorLiteral(float[] vector) {
        if (vector == null || vector.length == 0) {
            return null;
        }
        StringBuilder sb = new StringBuilder(vector.length * 10 + 2);
        sb.append('[');
        for (int i = 0; i < vector.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(vector[i]);
        }
        sb.append(']');
        return sb.toString();
    }

    /**
     * 确定性本地特征哈希 L2 归一化向量（支持离线无网环境运行评测与单测）。
     */
    public static float[] localFeatureHashVector(String text) {
        float[] vec = new float[DEFAULT_DIM];
        List<String> tokens = Bm25Tokenizer.tokenize(text);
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

    private static void addHashFeature(float[] vec, String feature, float weight) {
        int h = feature.hashCode();
        int bucket = Math.floorMod(h, DEFAULT_DIM);
        float sign = ((h >>> 16) & 1) == 0 ? 1.0f : -1.0f;
        vec[bucket] += sign * weight;
    }
}
