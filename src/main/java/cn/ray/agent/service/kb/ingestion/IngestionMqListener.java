package cn.ray.agent.service.kb.ingestion;

import cn.ray.agent.config.RabbitMqConfig;
import cn.ray.agent.entity.IngestionTaskEntity;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.stereotype.Component;

import java.io.IOException;

/**
 * RabbitMQ 入库任务消费者（手动 ACK 模式）。
 *
 * 为什么要开启手动 ACK（ackMode = "MANUAL"）且 basicReject(requeue = false)？
 * 1. 如果用自动 ACK，消息刚发到消费者内存、还没写进 PostgreSQL 时进程重启，消息就直接蒸发了。
 * 2. 如果异常时盲目设 requeue = true，一条损坏的毒丸消息会在 1 秒内疯狂弹回重消费成千上万次打爆日志与 CPU；
 *    设为 requeue = false 让异常消息进死信队列（DLQ）留存现场，而可恢复的重试统一由数据库 Outbox 的 next_attempt_at 延迟调度！
 */
@Slf4j
@Component
@ConditionalOnBean(ConnectionFactory.class)
@RequiredArgsConstructor
public class IngestionMqListener {

    private final IngestionService ingestionService;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @RabbitListener(queues = RabbitMqConfig.QUEUE, ackMode = "MANUAL", concurrency = "1")
    public void onMessage(Message message, Channel channel) throws IOException {
        long deliveryTag = message.getMessageProperties().getDeliveryTag();
        try {
            IngestionTaskEntity.TaskMessage payload = objectMapper.readValue(
                    message.getBody(), IngestionTaskEntity.TaskMessage.class);
            ingestionService.processTask(payload);
            channel.basicAck(deliveryTag, false);
        } catch (Exception unexpected) {
            log.warn("[MQ] 入库消息处理发生未收敛异常，转入死信队列: {}", unexpected.getMessage());
            channel.basicReject(deliveryTag, false);
        }
    }
}
