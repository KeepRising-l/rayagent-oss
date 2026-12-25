package cn.ray.agent.service.kb.ingestion;

import cn.ray.agent.config.RabbitMqConfig;
import cn.ray.agent.entity.IngestionTaskEntity;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * RabbitMQ 出站投递适配器（与入站消费 IngestionMqListener 成对）：
 * 以持久化 JSON 发送任务消息，并在 5 秒内等待 Broker Publisher Confirm ACK 与路由检查。
 */
@Component
@ConditionalOnProperty(name = "ray.rabbitmq.enabled", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
public class RabbitIngestionTaskDispatcher implements IngestionTaskDispatcher {

    private final RabbitTemplate rabbitTemplate;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Override
    public void publish(IngestionTaskEntity.TaskMessage payload) throws Exception {
        MessageProperties props = new MessageProperties();
        props.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        props.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
        props.setMessageId(payload.taskId());

        CorrelationData correlation = new CorrelationData(UUID.randomUUID().toString());
        Message message = new Message(objectMapper.writeValueAsBytes(payload), props);
        rabbitTemplate.send(RabbitMqConfig.EXCHANGE, RabbitMqConfig.ROUTING_KEY, message, correlation);

        CorrelationData.Confirm confirm = correlation.getFuture().get(5, TimeUnit.SECONDS);
        if (confirm == null || !confirm.isAck() || correlation.getReturned() != null) {
            throw new IllegalStateException("RabbitMQ Broker 未确认接收或路由失败");
        }
    }
}
