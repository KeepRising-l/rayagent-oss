package cn.ray.agent.service.kb.rag;

import cn.ray.agent.client.EmbeddingClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;

/**
 * 查询向量（Query Embedding）Redis 缓存（带安全降级穿透）。
 *
 * 为什么要单独缓存“查询句向量”而不缓存入库文档分块向量？
 * 1. 文档入库是一次性后台离线过程，且每次批量 32 条已经做过分批压缩；
 * 2. 线上问答高频重复提问、查询改写、并发追问会反复对短查询调公网 Embedding API（每次 ~150~500ms 且计费）；
 * 3. Key 显式绑定 model 名称与归一化查询摘要 SHA-256，切换向量模型后天然隔离不串读旧维度。
 */
@Slf4j
@Component
public class QueryEmbeddingCache implements EmbeddingClient.EmbeddingCache {

    private static final String KEY_PREFIX = "rayagent:emb:v1:";

    private final StringRedisTemplate redisTemplate;

    @Value("${ray.cache.embedding-ttl-hours:24}")
    private long ttlHours = 24L;

    @Autowired
    public QueryEmbeddingCache(ObjectProvider<StringRedisTemplate> redisTemplateProvider) {
        this(redisTemplateProvider == null ? null : redisTemplateProvider.getIfAvailable());
    }

    public QueryEmbeddingCache(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    public float[] get(String model, String text) {
        if (redisTemplate == null || text == null || text.isBlank()) {
            return null;
        }
        String key = buildKey(model, text);
        try {
            String raw = redisTemplate.opsForValue().get(key);
            if (raw == null || raw.isBlank()) {
                return null;
            }
            return decodeVector(raw);
        } catch (Exception e) {
            log.warn("[EmbCache] 读取 Redis 向量缓存失败，自动穿透回远端计算: {}", e.getMessage());
            return null;
        }
    }

    public void put(String model, String text, float[] vector) {
        if (redisTemplate == null || text == null || text.isBlank() || vector == null || vector.length == 0) {
            return;
        }
        String key = buildKey(model, text);
        try {
            Duration ttl = Duration.ofHours(Math.max(1L, ttlHours));
            redisTemplate.opsForValue().set(key, encodeVector(vector), ttl);
        } catch (Exception e) {
            log.warn("[EmbCache] 写入 Redis 向量缓存失败（忽略不影响主链路）: {}", e.getMessage());
        }
    }

    static String buildKey(String model, String text) {
        String safeModel = (model == null || model.isBlank()) ? "default" : model.trim().replace(':', '_');
        String normalized = normalizeQuery(text);
        return KEY_PREFIX + safeModel + ":" + sha256Hex(normalized);
    }

    static String normalizeQuery(String text) {
        if (text == null) {
            return "";
        }
        return text.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    static String encodeVector(float[] vector) {
        ByteBuffer buf = ByteBuffer.allocate(vector.length * Float.BYTES).order(ByteOrder.BIG_ENDIAN);
        for (float v : vector) {
            buf.putFloat(v);
        }
        return Base64.getEncoder().encodeToString(buf.array());
    }

    static float[] decodeVector(String encoded) {
        byte[] bytes = Base64.getDecoder().decode(encoded);
        if (bytes.length == 0 || bytes.length % Float.BYTES != 0) {
            throw new IllegalArgumentException("非法缓存向量字节长度: " + bytes.length);
        }
        ByteBuffer buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
        float[] vec = new float[bytes.length / Float.BYTES];
        for (int i = 0; i < vec.length; i++) {
            vec[i] = buf.getFloat();
        }
        return vec;
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
}
