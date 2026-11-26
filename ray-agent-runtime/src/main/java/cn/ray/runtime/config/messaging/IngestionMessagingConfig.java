package cn.ray.runtime.config.messaging;

import cn.ray.runtime.infrastructure.messaging.rabbitmq.RabbitIngestionAdapter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.amqp.core.*;
import org.springframework.amqp.rabbit.annotation.EnableRabbit;
/** 按功能装配依赖，运行状态仍由请求独立持有。 */
@Configuration
@EnableRabbit
public class IngestionMessagingConfig {
    @Bean
    public Declarables ingestionQueues() {
        DirectExchange exchange = new DirectExchange(RabbitIngestionAdapter.EXCHANGE, true, false);
        DirectExchange deadExchange = new DirectExchange(RabbitIngestionAdapter.DEAD_EXCHANGE, true, false);
        Queue queue = QueueBuilder.durable(RabbitIngestionAdapter.QUEUE)
                .deadLetterExchange(RabbitIngestionAdapter.DEAD_EXCHANGE).deadLetterRoutingKey("failed").build();
        Queue deadQueue = QueueBuilder.durable(RabbitIngestionAdapter.DEAD_QUEUE).build();
        return new Declarables(exchange, deadExchange, queue, deadQueue,
                BindingBuilder.bind(queue).to(exchange).with(RabbitIngestionAdapter.ROUTING_KEY),
                BindingBuilder.bind(deadQueue).to(deadExchange).with("failed"));
    }
}
