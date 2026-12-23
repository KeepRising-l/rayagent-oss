package cn.ray.agent.service.kb.ingestion;

import cn.ray.agent.entity.IngestionTaskEntity;

/**
 * Outbox 异步入库任务出站投递接缝。
 * 生产环境由 RabbitIngestionTaskDispatcher 实现（RabbitMQ + Publisher Confirm），测试环境可直接替换为轻量内存实现。
 */
@FunctionalInterface
public interface IngestionTaskDispatcher {

    void publish(IngestionTaskEntity.TaskMessage payload) throws Exception;
}
