package cn.ray.application.kb.ingestion;

import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class IngestionDispatcherTest {
    final IngestionTaskRepository tasks = mock(IngestionTaskRepository.class);
    final IngestionMessagePublisher publisher = mock(IngestionMessagePublisher.class);
    final IngestionTask task = new IngestionTask(UUID.randomUUID(), 1L, 2L, 3,
            "key", "test.txt", null, IngestionTask.Status.PENDING, 0, null, Instant.now(), Instant.now());

    @Test void publishedStateIsWrittenOnlyAfterTheBrokerConfirmation() {
        when(tasks.publishable(eq(20), any())).thenReturn(List.of(task));
        new IngestionDispatcher(tasks, publisher).dispatch();
        var order = inOrder(tasks, publisher);
        order.verify(publisher).publish(new IngestionTask.Message(task.id(), 3, 1));
        order.verify(tasks).published(task.id());
    }

    @Test void unconfirmedMessagesRemainEligibleForLaterDispatch() {
        when(tasks.publishable(eq(20), any())).thenReturn(List.of(task));
        doThrow(new IllegalStateException()).when(publisher).publish(any());
        new IngestionDispatcher(tasks, publisher).dispatch();
        verify(tasks).publishFailed(task.id());
        verify(tasks, never()).published(any());
    }
}
