package cn.ray.runtime.infrastructure.messaging.rabbitmq;

import cn.ray.application.kb.ingestion.IngestionTask;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.*;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RabbitIngestionAdapterTest {
    final RabbitTemplate rabbit = mock(RabbitTemplate.class);
    final ObjectMapper json = new ObjectMapper();
    final RabbitIngestionAdapter adapter = new RabbitIngestionAdapter(rabbit, json);
    final IngestionTask.Message task = new IngestionTask.Message(UUID.randomUUID(), 2, 1);

    @Test void persistentPublishRequiresAnAckAndNoReturnedMessage() {
        doAnswer(i -> {
            Message message = i.getArgument(2);
            assertEquals(MessageDeliveryMode.PERSISTENT, message.getMessageProperties().getDeliveryMode());
            CorrelationData data = i.getArgument(3);
            data.getFuture().complete(new CorrelationData.Confirm(true, null));
            return null;
        }).when(rabbit).send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));
        assertDoesNotThrow(() -> adapter.publish(task));
    }

    @Test void ackedButUnroutableMessagesAreNotTreatedAsPublished() {
        doAnswer(i -> {
            CorrelationData data = i.getArgument(3);
            data.setReturned(new ReturnedMessage(i.getArgument(2), 312, "NO_ROUTE", "exchange", "key"));
            data.getFuture().complete(new CorrelationData.Confirm(true, null));
            return null;
        }).when(rabbit).send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));
        assertThrows(IllegalStateException.class, () -> adapter.publish(task));
    }
}
