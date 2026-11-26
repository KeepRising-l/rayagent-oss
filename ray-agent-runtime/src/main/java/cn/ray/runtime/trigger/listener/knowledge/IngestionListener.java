package cn.ray.runtime.trigger.listener.knowledge;

import cn.ray.application.kb.ingestion.IngestionService;
import cn.ray.application.kb.ingestion.IngestionTask;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;
import java.io.IOException;

/** 消费入口：业务状态提交后 ACK，未能完成业务收尾时拒绝并进入死信队列。 */
@Slf4j
@Component
@RequiredArgsConstructor
public class IngestionListener {
    private final IngestionService ingestion;
    private final ObjectMapper json;

    @RabbitListener(queues = "ray.kb.ingest.q", ackMode = "MANUAL", concurrency = "1")
    public void consume(Message message, Channel channel) throws IOException {
        long deliveryTag = message.getMessageProperties().getDeliveryTag();
        try {
            IngestionTask.Message task = json.readValue(message.getBody(), IngestionTask.Message.class);
            ingestion.process(task);
        } catch (Exception failure) {
            // 持久化重试结果失败等异常进入 DLQ；数据库任务会被投递器/租约恢复再次调度。
            log.warn("[Ingestion] 消费未完成，消息进入死信队列，异常类型={}", failure.getClass().getSimpleName());
            channel.basicReject(deliveryTag, false);
            return;
        }
        // process 返回前，成功结果或重试/失败状态已经提交；重复消息也可安全 ACK。
        channel.basicAck(deliveryTag, false);
    }
}
