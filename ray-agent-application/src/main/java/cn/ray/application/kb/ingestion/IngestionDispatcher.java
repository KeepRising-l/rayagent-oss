package cn.ray.application.kb.ingestion;

import lombok.extern.slf4j.Slf4j;
import java.time.Duration;

/** 数据库事务与 MQ 不做分布式事务：投递成功才标记 PUBLISHED，未确认会再次投递。 */
@Slf4j
public class IngestionDispatcher {
    private final IngestionTaskRepository tasks;
    private final IngestionMessagePublisher publisher;
    public IngestionDispatcher(IngestionTaskRepository tasks, IngestionMessagePublisher publisher) {
        this.tasks = tasks;
        this.publisher = publisher;
    }

    public void dispatch() {
        for (IngestionTask task : tasks.publishable(20, Duration.ofMinutes(3))) {
            try {
                publisher.publish(new IngestionTask.Message(task.id(), task.documentVersion(), 1));
                tasks.published(task.id());
            } catch (Exception e) {
                tasks.publishFailed(task.id());
                log.warn("[Ingestion] task={} 投递未确认，稍后重发", task.id());
                break;
            }
        }
    }
}
