package cn.ray.agent.config;

import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * RabbitMQ 队列拓扑配置：主队列绑定死信交换机（DLX），消费端一旦 basicReject(requeue=false) 自动进入死信队列留存排查。
 */
@Configuration
@ConditionalOnProperty(name = "ray.rabbitmq.enabled", havingValue = "true", matchIfMissing = true)
public class RabbitMqConfig {

    public static final String EXCHANGE = "ray.kb.ingest";
    public static final String QUEUE = "ray.kb.ingest.q";
    public static final String ROUTING_KEY = "ingest";
    public static final String DEAD_EXCHANGE = "ray.kb.ingest.dlx";
    public static final String DEAD_QUEUE = "ray.kb.ingest.dlq";
    public static final String DEAD_ROUTING_KEY = "failed";

    public static final String EVO_EXCHANGE = "ray.evo";
    public static final String EVO_QUEUE = "ray.evo.q";
    public static final String EVO_ROUTING_KEY = "evo";
    public static final String EVO_DEAD_EXCHANGE = "ray.evo.dlx";
    public static final String EVO_DEAD_QUEUE = "ray.evo.dlq";
    public static final String EVO_DEAD_ROUTING_KEY = "failed";

    @Bean
    public Declarables evolutionDeclarables() {
        DirectExchange exchange = new DirectExchange(EVO_EXCHANGE, true, false);
        DirectExchange deadExchange = new DirectExchange(EVO_DEAD_EXCHANGE, true, false);
        Queue mainQueue = QueueBuilder.durable(EVO_QUEUE)
                .deadLetterExchange(EVO_DEAD_EXCHANGE)
                .deadLetterRoutingKey(EVO_DEAD_ROUTING_KEY)
                .build();
        Queue deadQueue = QueueBuilder.durable(EVO_DEAD_QUEUE).build();
        return new Declarables(
                exchange,
                deadExchange,
                mainQueue,
                deadQueue,
                BindingBuilder.bind(mainQueue).to(exchange).with(EVO_ROUTING_KEY),
                BindingBuilder.bind(deadQueue).to(deadExchange).with(EVO_DEAD_ROUTING_KEY)
        );
    }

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
