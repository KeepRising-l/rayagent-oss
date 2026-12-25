package cn.ray.agent.service.evolution;

import cn.ray.agent.config.RabbitMqConfig;
import cn.ray.agent.entity.EvolutionTaskEntity;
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

@Component
@ConditionalOnProperty(name = "ray.rabbitmq.enabled", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
public class RabbitEvolutionTaskDispatcher implements EvolutionTaskDispatcher {

    private final RabbitTemplate rabbitTemplate;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Override
    public void publish(EvolutionTaskEntity.TaskMessage payload) throws Exception {
        MessageProperties props = new MessageProperties();
        props.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        props.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
        props.setMessageId(payload.taskId());

        CorrelationData correlation = new CorrelationData(UUID.randomUUID().toString());
        Message message = new Message(objectMapper.writeValueAsBytes(payload), props);
        rabbitTemplate.send(RabbitMqConfig.EVO_EXCHANGE, RabbitMqConfig.EVO_ROUTING_KEY, message, correlation);

        CorrelationData.Confirm confirm = correlation.getFuture().get(5, TimeUnit.SECONDS);
        if (confirm == null || !confirm.isAck() || correlation.getReturned() != null) {
            throw new IllegalStateException("RabbitMQ 进化队列 Broker 未确认接收");
        }
    }
}
