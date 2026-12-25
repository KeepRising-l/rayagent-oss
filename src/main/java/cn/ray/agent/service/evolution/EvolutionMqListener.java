package cn.ray.agent.service.evolution;

import cn.ray.agent.config.RabbitMqConfig;
import cn.ray.agent.entity.EvolutionTaskEntity;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.IOException;

/**
 * 后台自进化与复盘任务 RabbitMQ 消费者（手动 ACK + 死信队列兜底）。
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "ray.rabbitmq.enabled", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
public class EvolutionMqListener {

    private final EvolutionService evolutionService;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @RabbitListener(queues = RabbitMqConfig.EVO_QUEUE, ackMode = "MANUAL", concurrency = "1")
    public void onMessage(Message message, Channel channel) throws IOException {
        long deliveryTag = message.getMessageProperties().getDeliveryTag();
        try {
            EvolutionTaskEntity.TaskMessage payload = objectMapper.readValue(
                    message.getBody(), EvolutionTaskEntity.TaskMessage.class);
            evolutionService.processTask(payload);
            channel.basicAck(deliveryTag, false);
        } catch (Exception unexpected) {
            log.warn("[EvoMQ] 进化任务消费异常，转入死信队列: {}", unexpected.getMessage());
            channel.basicReject(deliveryTag, false);
        }
    }
}
