package cn.ray.runtime.config;

import cn.ray.application.admin.service.AdminQueryService;
import cn.ray.application.identity.port.LlmKeyMigrationPort;
import cn.ray.application.identity.service.AuthService;
import cn.ray.application.identity.service.LoginTokenService;
import cn.ray.application.kb.ingestion.IngestionDispatcher;
import cn.ray.application.kb.ingestion.IngestionService;
import cn.ray.runtime.config.agent.AgentConfig;
import cn.ray.runtime.config.executor.ChatExecutorConfig;
import cn.ray.runtime.config.knowledge.KnowledgeConfig;
import cn.ray.runtime.config.messaging.IngestionMessagingConfig;
import cn.ray.runtime.infrastructure.adapter.repository.admin.JdbcAdminQueryAdapter;
import cn.ray.runtime.infrastructure.adapter.repository.identity.LlmKeyMigrationAdapter;
import cn.ray.runtime.infrastructure.adapter.repository.identity.UserRepositoryImpl;
import cn.ray.runtime.infrastructure.messaging.rabbitmq.RabbitIngestionAdapter;
import cn.ray.runtime.infrastructure.security.AesSecretCipher;
import cn.ray.runtime.trigger.http.chat.ChatController;
import cn.ray.runtime.trigger.http.common.SpaForwardController;
import cn.ray.runtime.trigger.http.common.auth.AuthTokenInterceptor;
import cn.ray.runtime.trigger.job.identity.LoginTokenCleanupScheduler;
import cn.ray.runtime.trigger.job.knowledge.IngestionScheduler;
import cn.ray.runtime.trigger.listener.knowledge.IngestionListener;
import cn.ray.runtime.trigger.runner.identity.LlmKeyMigrationRunner;
import com.rabbitmq.client.Channel;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import java.util.Set;
import java.util.stream.Collectors;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 只扫描组件元数据与调用薄入口，不启动定时器、Broker、数据库或模型。 */
class PackageWiringTest {
    @Test void defaultRootScanFindsMovedComponentsAndSplitConfigurationWithoutInstantiatingThem() {
        var scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(Component.class));
        Set<String> components = scanner.findCandidateComponents("cn.ray").stream()
                .map(definition -> definition.getBeanClassName()).collect(Collectors.toSet());
        for (Class<?> component : new Class<?>[]{AgentConfig.class, KnowledgeConfig.class, ChatExecutorConfig.class,
                IngestionMessagingConfig.class, ChatController.class, SpaForwardController.class, AuthTokenInterceptor.class,
                IngestionListener.class, IngestionScheduler.class, LoginTokenCleanupScheduler.class, LlmKeyMigrationRunner.class,
                AuthService.class, UserRepositoryImpl.class, AesSecretCipher.class, AdminQueryService.class,
                JdbcAdminQueryAdapter.class, LlmKeyMigrationAdapter.class}) {
            assertTrue(components.contains(component.getName()), component.getName());
        }
        assertFalse(components.contains("cn.ray.runtime.config.AgentConfig"));
        assertFalse(components.contains("cn.ray.identity.adapter.UserRepositoryImpl"));
    }

    @Test void movedListenerAndQueueWiringKeepDurableQueueDeadLetterRoutingAndManualAck() throws Exception {
        var declarations = new IngestionMessagingConfig().ingestionQueues().getDeclarables();
        Queue queue = declarations.stream().filter(Queue.class::isInstance).map(Queue.class::cast)
                .filter(candidate -> candidate.getName().equals(RabbitIngestionAdapter.QUEUE)).findFirst().orElseThrow();
        assertTrue(queue.isDurable());
        assertEquals(RabbitIngestionAdapter.DEAD_EXCHANGE, queue.getArguments().get("x-dead-letter-exchange"));
        assertEquals("failed", queue.getArguments().get("x-dead-letter-routing-key"));
        assertTrue(declarations.stream().filter(Binding.class::isInstance).map(Binding.class::cast)
                .anyMatch(binding -> binding.getDestination().equals(RabbitIngestionAdapter.QUEUE)
                        && binding.getExchange().equals(RabbitIngestionAdapter.EXCHANGE)
                        && binding.getRoutingKey().equals(RabbitIngestionAdapter.ROUTING_KEY)));
        var listener = IngestionListener.class.getMethod("consume", Message.class, Channel.class).getAnnotation(RabbitListener.class);
        assertArrayEquals(new String[]{RabbitIngestionAdapter.QUEUE}, listener.queues());
        assertEquals("MANUAL", listener.ackMode());
        assertEquals("1", listener.concurrency());
    }

    @Test void schedulingAndStartupEntrypointsKeepOriginalIntervalsAndDelegateOnlyToUseCases() throws Exception {
        var dispatcher = mock(IngestionDispatcher.class);
        var ingestion = mock(IngestionService.class);
        var scheduler = new IngestionScheduler(dispatcher, ingestion);
        scheduler.dispatch();
        var order = inOrder(ingestion, dispatcher);
        order.verify(ingestion).recoverExpired();
        order.verify(dispatcher).dispatch();
        scheduler.heartbeat();
        verify(ingestion).heartbeat();
        assertEquals("${kb.ingestion.dispatch-interval-ms:3000}",
                IngestionScheduler.class.getMethod("dispatch").getAnnotation(Scheduled.class).fixedDelayString());
        assertEquals("${kb.ingestion.heartbeat-interval-ms:30000}",
                IngestionScheduler.class.getMethod("heartbeat").getAnnotation(Scheduled.class).fixedDelayString());
        var tokens = mock(LoginTokenService.class);
        new LoginTokenCleanupScheduler(tokens).purge();
        verify(tokens).purgeExpired();
        var interval = LoginTokenCleanupScheduler.class.getMethod("purge").getAnnotation(Scheduled.class);
        assertEquals(3_600_000, interval.fixedDelay());
        assertEquals(300_000, interval.initialDelay());
        var migration = mock(LlmKeyMigrationPort.class);
        doThrow(new IllegalStateException("storage unavailable")).when(migration).migratePlaintextKeys();
        assertDoesNotThrow(() -> new LlmKeyMigrationRunner(migration).run(null));
        verify(migration).migratePlaintextKeys();
    }
}
