package cn.ray.runtime.support;

import cn.ray.application.agent.memory.MemoryRepository;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
/** 用于应用编排测试的可重用内存仓储；实际 SQL 另行做 PostgreSQL 集成验证。 */
public final class TestMemoryRepository implements MemoryRepository {
    private final Map<Long, Entry> entries = new HashMap<>();
    private final AtomicLong ids = new AtomicLong();
    @Override public List<Entry> list(long userId) {
        return entries.values().stream().filter(entry -> entry.userId() == userId)
                .sorted(java.util.Comparator.comparing(Entry::id).reversed()).toList();
    }
    @Override public Entry save(long userId, String content, float[] vector, Long session) {
        Entry entry = new Entry(ids.incrementAndGet(), userId, content, session, LocalDateTime.now());
        entries.put(entry.id(), entry);
        return entry;
    }
    @Override public boolean update(long userId, long id, String content, float[] vector) {
        Entry old = entries.get(id);
        if (old == null || old.userId() != userId) return false;
        entries.put(id, new Entry(id, userId, content, old.sourceSessionId(), LocalDateTime.now()));
        return true;
    }
    @Override public boolean delete(long userId, long id) {
        Entry old = entries.get(id);
        if (old == null || old.userId() != userId) return false;
        entries.remove(id);
        return true;
    }
    @Override public List<Entry> search(long userId, float[] vector, int limit) {
        return list(userId).stream().limit(limit).toList();
    }
}
