package cn.ray.application.kb.ingestion;

public interface IngestionMessagePublisher {
    /** Broker 确认且消息可路由时才成功返回。 */
    void publish(IngestionTask.Message message);
}
