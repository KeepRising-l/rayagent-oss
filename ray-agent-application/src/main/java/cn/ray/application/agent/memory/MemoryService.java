package cn.ray.application.agent.memory;

import cn.ray.application.kb.port.EmbeddingPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** 明确授权的记忆写入与个人记忆管理。数据库是主数据，Markdown 是导出视图。 */
@Slf4j
@RequiredArgsConstructor
public class MemoryService {
    private static final Pattern TERMS = Pattern.compile("[a-z][a-z0-9+#.-]*|[\\p{IsHan}]{2,}");
    private static final Set<String> COMMON_TERMS = Set.of("解释", "一下", "介绍", "什么", "怎么", "如何", "帮我", "请问", "一个", "总结", "继续", "回答", "问题", "一下子");
    private static final Pattern SECRETS = Pattern.compile(
            "(?i)(password|api[_ -]?key|access[_ -]?token|authorization|bearer\\s+|密码|口令|密钥|sk-[a-z0-9_-]{8,})");
    private final MemoryRepository repository;
    private final EmbeddingPort embedding;
    private final Map<String, float[]> vectorCache = new LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, float[]> eldest) {
            return size() > 128;
        }
    };

    public List<MemoryRepository.Entry> list(long userId) { return repository.list(userId); }

    public MemoryRepository.Entry save(long userId, String content, Long sourceSessionId) {
        String clean = validate(content);
        List<MemoryRepository.Entry> existing = list(userId);
        for (MemoryRepository.Entry entry : existing) {
            if (entry.content().equals(clean)) return entry;
        }
        if (existing.size() >= 200) throw new IllegalArgumentException("最多保存 200 条记忆，请先整理已有记忆");
        return repository.save(userId, clean, vector(clean), sourceSessionId);
    }

    public boolean update(long userId, long id, String content) {
        String clean = validate(content);
        List<MemoryRepository.Entry> own = list(userId);
        if (own.stream().noneMatch(entry -> entry.id() == id)) return false;
        if (own.stream().anyMatch(entry -> entry.id() != id && entry.content().equals(clean))) {
            throw new IllegalArgumentException("已存在相同记忆，请合并或删除重复项");
        }
        return repository.update(userId, id, clean, vector(clean));
    }

    public boolean delete(long userId, long id) { return repository.delete(userId, id); }

    public List<MemoryRepository.Entry> relevant(long userId, String query) {
        return relevant(userId, query, true);
    }

    /** 快速模式避免额外的远程 Embedding 请求，仍保留偏好与关键词匹配。 */
    public List<MemoryRepository.Entry> relevant(long userId, String query, boolean semantic) {
        List<MemoryRepository.Entry> own = list(userId);
        if (own.isEmpty()) return List.of();
        List<MemoryRepository.Entry> semanticHits = List.of();
        float[] queryVector = semantic ? vector(query) : null;
        if (queryVector != null) {
            try {
                semanticHits = repository.search(userId, queryVector, 4);
            } catch (RuntimeException e) {
                log.debug("记忆向量查询不可用，使用文本匹配");
            }
        }
        String normalized = query == null ? "" : query.toLowerCase(Locale.ROOT);
        var matches = new LinkedHashMap<Long, MemoryRepository.Entry>();
        for (MemoryRepository.Entry entry : own) {
            String text = entry.content().toLowerCase(Locale.ROOT);
            if (matchesTopic(normalized, text)) matches.put(entry.id(), entry);
        }
        // 仅接受本账号列表中的记录；去重后再补通用表达偏好，不把饮食/爱好无条件注入。
        if (semanticHits != null) for (MemoryRepository.Entry hit : semanticHits) {
            own.stream().filter(entry -> entry.id() == hit.id()).findFirst()
                    .ifPresent(entry -> matches.putIfAbsent(entry.id(), entry));
        }
        for (MemoryRepository.Entry entry : own) {
            if (responsePreference(normalized, entry.content())) matches.putIfAbsent(entry.id(), entry);
        }
        return matches.values().stream().limit(4).toList();
    }

    private static boolean matchesTopic(String query, String text) {
        var matcher = TERMS.matcher(query);
        while (matcher.find()) {
            String term = matcher.group();
            if (term.charAt(0) <= 'z' && term.charAt(0) >= 'a') {
                if (term.length() >= 2 && Pattern.compile("(?<![a-z0-9])" + Pattern.quote(term) + "(?![a-z0-9])").matcher(text).find()) return true;
            } else {
                int[] points = term.codePoints().toArray();
                for (int i = 0; i + 1 < points.length; i++) {
                    String pair = new String(points, i, 2);
                    if (!COMMON_TERMS.contains(pair) && text.contains(pair)) return true;
                }
            }
        }
        return false;
    }

    private static boolean responsePreference(String query, String text) {
        return text.matches("(?is).*(回答|回复|讲解|解释).{0,12}(简洁|简短|详细|通俗|中文|英文|先给结论|先说结论|举例).*")
                || text.matches("(?is).*(用|使用)(中文|英文).{0,4}(回答|回复|讲解|解释).*")
                || (query.matches("(?is).*(代码|编程|程序|算法|循环|线程|接口|泛型|数据库|缓存|java|python|kotlin|javascript|sql).*")
                    && text.matches("(?is).*(java|python|kotlin|javascript|sql|代码).{0,12}(示例|例子).*"));
    }

    public String markdown(long userId) {
        StringBuilder out = new StringBuilder("# MEMORY\n\n");
        for (MemoryRepository.Entry entry : list(userId)) {
            out.append("- [").append(entry.id()).append("] ")
                    .append(entry.content().replace("\n", " ")).append("\n");
        }
        return out.toString();
    }

    public static String validate(String content) {
        if (content == null || content.isBlank()) throw new IllegalArgumentException("记忆内容不能为空");
        String clean = content.trim().replaceAll("\\s+", " ");
        if (clean.length() > 1000) throw new IllegalArgumentException("每条记忆最多 1000 字符");
        if (SECRETS.matcher(clean).find()) throw new IllegalArgumentException("不保存密码、密钥或认证凭据，请移除相关内容");
        return clean;
    }

    private float[] vector(String text) {
        if (text == null || text.isBlank()) return null;
        String clean = text.trim();
        synchronized (vectorCache) {
            float[] cached = vectorCache.get(clean);
            if (cached != null) return cached;
        }
        try {
            float[] result = embedding.embed(clean);
            if (result == null || result.length != 1024) return null;
            for (float value : result) if (!Float.isFinite(value)) return null;
            synchronized (vectorCache) {
                vectorCache.put(clean, result);
            }
            return result;
        } catch (RuntimeException e) {
            log.debug("记忆 Embedding 暂不可用，保留原文管理能力");
            return null;
        }
    }
}
