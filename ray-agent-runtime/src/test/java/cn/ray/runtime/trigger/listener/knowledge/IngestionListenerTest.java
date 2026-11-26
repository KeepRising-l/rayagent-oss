package cn.ray.runtime.trigger.listener.knowledge;

import cn.ray.application.kb.ingestion.IngestionTask;
import cn.ray.application.kb.ingestion.IngestionService;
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

class IngestionListenerTest {
    final ObjectMapper json = new ObjectMapper();
    final IngestionService service = mock(IngestionService.class);
    final IngestionListener listener = new IngestionListener(service, json);
    final IngestionTask.Message task = new IngestionTask.Message(UUID.randomUUID(), 2, 1);

    @Test void consumerAcknowledgesOnlyAfterTheBusinessMethodReturns() throws Exception {
        Channel channel = mock(Channel.class);
        Message message = new Message(json.writeValueAsBytes(task), new MessageProperties());
        message.getMessageProperties().setDeliveryTag(8);
        doAnswer(i -> { verifyNoInteractions(channel); return null; }).when(service).process(task);
        listener.consume(message, channel);
        var order = inOrder(service, channel);
        order.verify(service).process(task);
        order.verify(channel).basicAck(8, false);
    }

    @Test void unpersistedFailuresGoToTheDeadLetterQueue() throws Exception {
        Channel channel = mock(Channel.class);
        Message message = new Message(json.writeValueAsBytes(task), new MessageProperties());
        message.getMessageProperties().setDeliveryTag(9);
        doThrow(new IllegalStateException()).when(service).process(task);
        listener.consume(message, channel);
        verify(channel).basicReject(9, false);
        verify(channel, never()).basicAck(anyLong(), anyBoolean());
    }
}
