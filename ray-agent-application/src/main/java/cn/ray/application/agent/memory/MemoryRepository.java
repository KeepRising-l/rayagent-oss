package cn.ray.application.agent.memory;

import java.time.LocalDateTime;
import java.util.List;

public interface MemoryRepository {
    record Entry(Long id, Long userId, String content, Long sourceSessionId, LocalDateTime updatedAt) {}
    List<Entry> list(long userId);
    Entry save(long userId, String content, float[] embedding, Long sourceSessionId);
    boolean update(long userId, long id, String content, float[] embedding);
    boolean delete(long userId, long id);
    List<Entry> search(long userId, float[] embedding, int limit);
}
