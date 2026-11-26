package cn.ray.runtime.infrastructure.messaging.rabbitmq;

import cn.ray.application.kb.ingestion.IngestionTask;
import cn.ray.application.kb.ingestion.IngestionMessagePublisher;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;

import java.util.UUID;
import java.util.concurrent.TimeUnit;


@Component
@RequiredArgsConstructor
public class RabbitIngestionAdapter implements IngestionMessagePublisher {
    public static final String EXCHANGE = "ray.kb.ingest";
    public static final String QUEUE = "ray.kb.ingest.q";
    public static final String ROUTING_KEY = "ingest";
    public static final String DEAD_EXCHANGE = "ray.kb.ingest.dlx";
    public static final String DEAD_QUEUE = "ray.kb.ingest.dlq";

    private final RabbitTemplate rabbit;
    private final ObjectMapper json;


    @Override public void publish(IngestionTask.Message task) {
        try {
            MessageProperties properties = new MessageProperties();
            properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
            properties.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
            properties.setMessageId(task.taskId().toString());
            CorrelationData correlation = new CorrelationData(UUID.randomUUID().toString());
            rabbit.send(EXCHANGE, ROUTING_KEY, new Message(json.writeValueAsBytes(task), properties), correlation);
            CorrelationData.Confirm confirm = correlation.getFuture().get(5, TimeUnit.SECONDS);
            if (!confirm.isAck() || correlation.getReturned() != null) {
                throw new IllegalStateException("Broker 未确认或任务消息不可路由");
            }
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("任务消息发送被中断", failure);
        } catch (Exception failure) {
            throw new IllegalStateException("任务消息发送未确认", failure);
        }
    }
}
