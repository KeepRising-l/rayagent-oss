package cn.ray.agent.config;

import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * RabbitMQ 队列拓扑配置：主队列绑定死信交换机（DLX），消费端一旦 basicReject(requeue=false) 自动进入死信队列留存排查。
 */
@Configuration
public class RabbitMqConfig {

    public static final String EXCHANGE = "ray.kb.ingest";
    public static final String QUEUE = "ray.kb.ingest.q";
    public static final String ROUTING_KEY = "ingest";
    public static final String DEAD_EXCHANGE = "ray.kb.ingest.dlx";
    public static final String DEAD_QUEUE = "ray.kb.ingest.dlq";
    public static final String DEAD_ROUTING_KEY = "failed";

    @Bean
    public Declarables ingestionDeclarables() {
        DirectExchange exchange = new DirectExchange(EXCHANGE, true, false);
        DirectExchange deadExchange = new DirectExchange(DEAD_EXCHANGE, true, false);
        Queue mainQueue = QueueBuilder.durable(QUEUE)
                .deadLetterExchange(DEAD_EXCHANGE)
                .deadLetterRoutingKey(DEAD_ROUTING_KEY)
                .build();
        Queue deadQueue = QueueBuilder.durable(DEAD_QUEUE).build();
        return new Declarables(
                exchange,
                deadExchange,
                mainQueue,
                deadQueue,
                BindingBuilder.bind(mainQueue).to(exchange).with(ROUTING_KEY),
                BindingBuilder.bind(deadQueue).to(deadExchange).with(DEAD_ROUTING_KEY)
        );
    }
}
