package cn.ray.application.identity.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 图形验证码（内存版，一次性使用）
 *
 * <p>登录连续失败达到阈值后启用，用于挡住脚本撞库。
 * 字符集剔除了 0/O/1/I 等易混字符，校验不区分大小写，验证通过即作废。
 */
@Service
public class CaptchaService {

    /** 剔除易混字符 0 O 1 I L 后剩余的字符集 */
    private static final char[] CHARS = "ABCDEFGHJKMNPQRSTUVWXYZ23456789".toCharArray();

    private static final int CODE_LENGTH = 4;

    private static final SecureRandom RANDOM = new SecureRandom();

    private record Entry(String code, long expiresAt) {
    }

    /** 校验结果：false 时给出可展示原因 */
    public record Challenge(String id, String code) {
    }

    @Value("${auth.captcha.ttl-seconds:120}")
    private int ttlSeconds = 120;

    private final Map<String, Entry> store = new ConcurrentHashMap<>();

    /**
     * 生成一枚验证码；返回的 code 只用于绘制图片，不下发前端
     */
    public Challenge issue() {
        purgeExpired();
        StringBuilder sb = new StringBuilder(CODE_LENGTH);
        for (int i = 0; i < CODE_LENGTH; i++) {
            sb.append(CHARS[RANDOM.nextInt(CHARS.length)]);
        }
        String id = java.util.UUID.randomUUID().toString().replace("-", "");
        String code = sb.toString();
        store.put(id, new Entry(code, System.currentTimeMillis() + ttlSeconds * 1000L));
        return new Challenge(id, code);
    }

    /**
     * 校验并作废；失败也作废，避免被反复试探
     */
    public boolean verify(String id, String input) {
        if (id == null || input == null) {
            return false;
        }
        Entry entry = store.remove(id.trim());
        if (entry == null || entry.expiresAt() < System.currentTimeMillis()) {
            return false;
        }
        return entry.code().equalsIgnoreCase(input.trim());
    }

    /** 是否需要校验验证码（图形验证码挑战是否存在） */
    public boolean exists(String id) {
        if (id == null) {
            return false;
        }
        Entry entry = store.get(id.trim());
        return entry != null && entry.expiresAt() >= System.currentTimeMillis();
    }

    public int activeCount() {
        purgeExpired();
        return store.size();
    }

    private void purgeExpired() {
        long now = System.currentTimeMillis();
        store.entrySet().removeIf(e -> e.getValue().expiresAt() < now);
    }
}
