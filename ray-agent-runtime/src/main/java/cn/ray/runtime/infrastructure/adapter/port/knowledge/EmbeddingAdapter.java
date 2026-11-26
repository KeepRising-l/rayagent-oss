package cn.ray.runtime.infrastructure.adapter.port.knowledge;

import cn.ray.application.admin.service.SystemConfigService;
import cn.ray.application.kb.port.EmbeddingPort;
import cn.ray.application.kb.port.EmbeddingConfigurationException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Semaphore;

/**
 * 向量化适配器 - 实现 EmbeddingPort
 *
 * 调用 bge-m3 模型将文本转换为向量（1024 维）
 *
 * 兼容两种服务端格式：
 * - OpenAI 兼容端（硅基流动）：POST /v1/embeddings
 *     请求 {"model": "...", "input": [...]}  响应 {"data": [{"index":0,"embedding":[...]}]}
 * - Ollama 本地：POST /api/embed
 *     请求 {"model": "...", "input": [...]}  响应 {"embeddings": [[...]]}
 */
@Component
public class EmbeddingAdapter implements EmbeddingPort {

    /**
     * 单次批量请求的最大文本条数。
     * 硅基流动对 batch 有上限限制，超过后分批请求。
     */
    private static final int MAX_BATCH_SIZE = 32;

    /**
     * 长文档多批次最大并发请求数（兼顾吞吐提速与远端限流安全）。
     */
    private static final int MAX_CONCURRENT_BATCHES = 3;

    private static final Logger log = LoggerFactory.getLogger(EmbeddingAdapter.class);

    private static final int DEFAULT_VECTOR_DIM = 1024;
    private static final String ADMIN_CONNECTIVITY_PROBE = "RayAgent 向量连通性自检";

    @Value("${embedding.api.url:${embedding.api-url:http://localhost:11434/api/embed}}")
    private String apiUrl;

    @Value("${embedding.api.key:${embedding.api-key:}}")
    private String apiKey;

    @Value("${embedding.model:bge-m3}")
    private String model;

    /** 本地特征哈希向量与真实语义向量不可混用，默认关闭；仅离线开发时显式开启。 */
    @Value("${embedding.local-fallback:false}")
    private boolean localFallbackEnabled = false;

    @Autowired(required = false)
    private SystemConfigService systemConfigService;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(30))
            .build();

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Override
    public float[] embed(String text) {
        return embedBatch(List.of(text)).get(0);
    }

    @Override
    public List<float[]> embedBatch(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }

        // 1. 同一批次内对完全相同的文本块去重，避免重复调用远端 Embedding API
        Map<String, Integer> uniqueIndexMap = new LinkedHashMap<>();
        List<String> uniqueTexts = new ArrayList<>(texts.size());
        int[] originToUnique = new int[texts.size()];
        for (int i = 0; i < texts.size(); i++) {
            String item = texts.get(i);
            Integer existingIdx = uniqueIndexMap.get(item);
            if (existingIdx == null) {
                existingIdx = uniqueTexts.size();
                uniqueIndexMap.put(item, existingIdx);
                uniqueTexts.add(item);
            }
            originToUnique[i] = existingIdx;
        }

        // 2. 按 MAX_BATCH_SIZE 切分批次
        List<List<String>> batches = new ArrayList<>();
        for (int from = 0; from < uniqueTexts.size(); from += MAX_BATCH_SIZE) {
            batches.add(uniqueTexts.subList(from, Math.min(from + MAX_BATCH_SIZE, uniqueTexts.size())));
        }

        List<float[]> uniqueEmbeddings = new ArrayList<>(uniqueTexts.size());
        if (batches.size() == 1) {
            uniqueEmbeddings.addAll(embedOneBatch(batches.get(0)));
        } else {
            // 多批次受限并发请求，按原批次顺序归并
            Semaphore semaphore = new Semaphore(MAX_CONCURRENT_BATCHES);
            List<CompletableFuture<List<float[]>>> futures = batches.stream()
                    .map(batch -> CompletableFuture.supplyAsync(() -> {
                        boolean acquired = false;
                        try {
                            semaphore.acquire();
                            acquired = true;
                            return embedOneBatch(batch);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            throw new RuntimeException("Embedding batch interrupted", ie);
                        } finally {
                            if (acquired) semaphore.release();
                        }
                    }))
                    .toList();

            try {
                for (CompletableFuture<List<float[]>> future : futures) {
                    uniqueEmbeddings.addAll(future.join());
                }
            } catch (CompletionException ce) {
                Throwable cause = ce.getCause();
                if (cause instanceof RuntimeException re) throw re;
                throw new RuntimeException("Embedding failed", cause);
            }
        }

        // 3. 按输入顺序还原向量列表
        List<float[]> result = new ArrayList<>(texts.size());
        for (int idx : originToUnique) {
            result.add(uniqueEmbeddings.get(idx));
        }
        return result;
    }

    /**
     * 远端向量服务直连探活：绝不吞掉 401/403/网络错误，真实反馈 API Key 是否可用。
     */
    @Override
    public ProbeResult probeRemoteConnectivity() {
        long start = System.currentTimeMillis();
        try {
            List<float[]> vectors = callRemoteEmbedding(List.of(ADMIN_CONNECTIVITY_PROBE), Duration.ofSeconds(15));
            long latency = System.currentTimeMillis() - start;
            int dim = (vectors.isEmpty() || vectors.get(0) == null) ? 0 : vectors.get(0).length;
            return new ProbeResult(true, false, dim, latency,
                    "远端向量服务连通正常（维度 " + dim + "，耗时 " + latency + "ms）");
        } catch (Exception e) {
            long latency = System.currentTimeMillis() - start;
            String reason = summarizeError(e);
            String msg = localFallbackEnabled
                    ? "远端向量服务不可用（" + reason + "）；当前已启用本地 1024 维特征哈希兜底，文档仍可入库，建议更换有效 Key"
                    : "远端向量服务不可用：" + reason;
            return new ProbeResult(false, localFallbackEnabled, localFallbackEnabled ? DEFAULT_VECTOR_DIM : 0, latency, msg);
        }
    }

    /**
     * 单次 HTTP 请求向量化一批文本
     */
    private List<float[]> embedOneBatch(List<String> batch) {
        try {
            return callRemoteEmbedding(batch, Duration.ofSeconds(60));
        } catch (EmbeddingConfigurationException e) {
            if (shouldUseLocalFallback(batch)) {
                log.warn("[EmbeddingAdapter] 远端向量服务未配置 ({})，自动降级为本地 1024 维特征哈希向量", e.getMessage());
                return embedBatchLocally(batch);
            }
            throw e;
        } catch (Exception e) {
            if (shouldUseLocalFallback(batch)) {
                log.warn("[EmbeddingAdapter] 远端向量服务调用异常 ({})，自动降级为本地 1024 维特征哈希向量", e.getMessage());
                return embedBatchLocally(batch);
            }
            if (e instanceof RuntimeException re) throw re;
            throw new RuntimeException("Embedding failed: " + e.getMessage(), e);
        }
    }

    private List<float[]> callRemoteEmbedding(List<String> batch, Duration timeout) throws Exception {
        String currentUrl = systemConfigService != null ? systemConfigService.getEmbeddingApiUrl() : apiUrl;
        String currentKey = systemConfigService != null ? systemConfigService.getEmbeddingApiKey() : apiKey;
        String currentModel = systemConfigService != null ? systemConfigService.getEmbeddingModel() : model;
        URI endpoint;
        try {
            endpoint = URI.create(currentUrl == null ? "" : currentUrl.trim());
            if (endpoint.getHost() == null || !("https".equalsIgnoreCase(endpoint.getScheme())
                    || "http".equalsIgnoreCase(endpoint.getScheme()))) throw new IllegalArgumentException();
        } catch (IllegalArgumentException failure) {
            throw new EmbeddingConfigurationException("服务器未配置有效的向量服务地址，请设置 embedding.api.url");
        }
        if (currentModel == null || currentModel.isBlank()) {
            throw new EmbeddingConfigurationException("服务器未配置向量模型，请设置 embedding.model");
        }
        if ("api.siliconflow.cn".equalsIgnoreCase(endpoint.getHost()) && (currentKey == null || currentKey.isBlank())) {
            throw new EmbeddingConfigurationException("服务器未配置向量服务密钥，请填写 embedding.api.key 后重新生成图谱；聊天模型密钥与向量服务配置相互独立");
        }

        String requestBody = objectMapper.writeValueAsString(new EmbedRequest(currentModel, batch));
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(endpoint)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .timeout(timeout);
        if (currentKey != null && !currentKey.isBlank()) {
            builder.header("Authorization", "Bearer " + currentKey);
        }

        HttpResponse<String> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IllegalStateException("Embedding API 返回 HTTP " + response.statusCode() + ": " + response.body());
        }
        JsonNode json = objectMapper.readTree(response.body());

        JsonNode dataNode = json.at("/data");
        if (dataNode.isArray() && !dataNode.isEmpty()) {
            int size = dataNode.size();
            float[][] placed = new float[size][];
            boolean allIndexed = true;
            for (JsonNode item : dataNode) {
                JsonNode indexNode = item.get("index");
                if (indexNode == null || !indexNode.canConvertToInt()
                        || indexNode.asInt() < 0 || indexNode.asInt() >= size) {
                    allIndexed = false;
                    break;
                }
                placed[indexNode.asInt()] = toFloatArray(item.get("embedding"));
            }
            if (allIndexed) {
                List<float[]> result = new ArrayList<>(size);
                for (float[] embedding : placed) {
                    if (embedding == null) {
                        throw new IllegalStateException("embedding 响应 index 不连续");
                    }
                    result.add(embedding);
                }
                return result;
            }
            List<float[]> result = new ArrayList<>(size);
            for (JsonNode item : dataNode) {
                result.add(toFloatArray(item.get("embedding")));
            }
            return result;
        }

        JsonNode embeddingsNode = json.at("/embeddings");
        if (embeddingsNode.isArray() && !embeddingsNode.isEmpty()) {
            List<float[]> result = new ArrayList<>(embeddingsNode.size());
            for (JsonNode item : embeddingsNode) {
                result.add(toFloatArray(item));
            }
            return result;
        }

        throw new IllegalStateException("无法解析 embedding 响应: " + response.body());
    }

    private static String summarizeError(Throwable error) {
        String msg = error == null ? null : error.getMessage();
        if (msg == null || msg.isBlank()) {
            return error == null ? "未知错误" : error.getClass().getSimpleName();
        }
        String singleLine = msg.replaceAll("[\\r\\n]+", " ").trim();
        return singleLine.length() > 140 ? singleLine.substring(0, 140) + "..." : singleLine;
    }

    private boolean shouldUseLocalFallback(List<String> batch) {
        if (!localFallbackEnabled || batch == null || batch.isEmpty()) {
            return false;
        }
        return !(batch.size() == 1 && ADMIN_CONNECTIVITY_PROBE.equals(batch.get(0)));
    }

    private List<float[]> embedBatchLocally(List<String> batch) {
        List<float[]> vectors = new ArrayList<>(batch.size());
        for (String text : batch) {
            vectors.add(localHashEmbed(text));
        }
        return vectors;
    }

    /**
     * 本地确定性 N-gram 特征哈希向量（1024 维 L2 归一化），在远端向量服务不可用或 Key 失效时提供零依赖兜底。
     */
    static float[] localHashEmbed(String text) {
        float[] vec = new float[DEFAULT_VECTOR_DIM];
        if (text == null || text.isBlank()) {
            vec[0] = 1.0f;
            return vec;
        }
        String normalized = text.toLowerCase(java.util.Locale.ROOT).trim();
        int len = normalized.length();
        for (int i = 0; i < len; i++) {
            char c1 = normalized.charAt(i);
            if (Character.isWhitespace(c1)) {
                continue;
            }
            accumulateFeature(vec, String.valueOf(c1), 1.0f);
            if (i + 1 < len && !Character.isWhitespace(normalized.charAt(i + 1))) {
                accumulateFeature(vec, normalized.substring(i, i + 2), 1.6f);
            }
            if (i + 2 < len && !Character.isWhitespace(normalized.charAt(i + 1))
                    && !Character.isWhitespace(normalized.charAt(i + 2))) {
                accumulateFeature(vec, normalized.substring(i, i + 3), 2.0f);
            }
        }
        double normSq = 0.0;
        for (float v : vec) {
            normSq += (double) v * v;
        }
        if (normSq <= 1e-12) {
            vec[0] = 1.0f;
            return vec;
        }
        float invNorm = (float) (1.0 / Math.sqrt(normSq));
        for (int i = 0; i < vec.length; i++) {
            vec[i] *= invNorm;
        }
        return vec;
    }

    private static void accumulateFeature(float[] vec, String feature, float weight) {
        int h1 = 0x811c9dc5;
        int h2 = 0x1b873593;
        for (int i = 0; i < feature.length(); i++) {
            int ch = feature.charAt(i);
            h1 ^= ch;
            h1 *= 0x01000193;
            h2 ^= (ch * 31 + i);
            h2 *= 0x85ebca6b;
        }
        int bucket = (h1 & 0x7fffffff) % DEFAULT_VECTOR_DIM;
        float sign = ((h2 & 1) == 0) ? 1.0f : -1.0f;
        vec[bucket] += sign * weight;
    }

    private float[] toFloatArray(JsonNode arrayNode) {
        if (arrayNode == null || !arrayNode.isArray()) {
            throw new IllegalStateException("embedding 字段缺失或格式错误");
        }
        float[] embedding = new float[arrayNode.size()];
        for (int i = 0; i < arrayNode.size(); i++) {
            embedding[i] = (float) arrayNode.get(i).asDouble();
        }
        return embedding;
    }

    /**
     * input 使用数组：单条与批量共用同一结构
     */
    private record EmbedRequest(String model, List<String> input) {}
}
