package cn.ray.application.agent.context;

import java.util.Optional;

public interface ContextSummaryRepository {
    record Summary(long coveredMessageId, String content) {}
    Optional<Summary> find(long userId, long sessionId);
    /** true 表示实际写入；false 表示已有相同或更靠后的覆盖位置。 */
    boolean advance(long userId, long sessionId, Summary summary);
}
