package cn.ray.runtime;

import cn.ray.application.agent.service.ChatApplicationService;
import cn.ray.application.identity.service.AuthService;
import cn.ray.application.kb.ingestion.IngestionService;
import cn.ray.application.kb.port.DocumentRepository;
import cn.ray.application.session.port.MessageRepository;
import cn.ray.application.usage.service.UsageCollector;
import cn.ray.domain.agent.service.armory.AgentArmoryService;
import cn.ray.domain.agent.service.execution.AgentExecutionService;
import cn.ray.domain.knowledge.service.answer.KnowledgeAnswerService;
import cn.ray.runtime.infrastructure.adapter.repository.document.DocumentRepositoryAdapter;
import cn.ray.runtime.infrastructure.adapter.repository.session.MessageRepositoryAdapter;
import cn.ray.runtime.infrastructure.messaging.rabbitmq.RabbitIngestionAdapter;
import cn.ray.runtime.infrastructure.security.AesSecretCipher;
import cn.ray.runtime.trigger.http.chat.ChatController;
import cn.ray.runtime.trigger.http.common.SpaForwardController;
import cn.ray.runtime.trigger.http.common.auth.AuthTokenInterceptor;
import cn.ray.runtime.trigger.job.identity.LoginTokenCleanupScheduler;
import cn.ray.runtime.trigger.job.knowledge.IngestionScheduler;
import cn.ray.runtime.trigger.listener.knowledge.IngestionListener;
import cn.ray.runtime.trigger.runner.identity.LlmKeyMigrationRunner;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Controller;
import org.springframework.stereotype.Repository;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * P6 接线验收：加载真实启动类与全部生产配置，不启动 Web 端口、不连数据库与 Broker。
 *
 * <p>与 {@link cn.ray.runtime.config.PackageWiringTest}（只读元数据）和
 * {@link cn.ray.runtime.config.agent.AgentConfigArmoryTest}（只注册 6 个配置类 + 端口替身）不同，
 * 本用例走完整组件扫描与自动配置，能暴露缺失 Bean、同类型多实现、@Value 占位符缺失、
 * 循环依赖等只在真实容器里才会出现的问题。
 *
 * <p>外部资源按"不连接"处理：数据源给一个不可达地址并把连接超时压到 1s，
 * SQL 初始化关闭，Rabbit 监听容器不自动启动。定时任务与启动迁移任务会因连不上库而
 * 记录错误日志——那是预期噪音，不影响接线结论；它们不参与断言。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/rayagent_wiring",
        "spring.datasource.username=postgres",
        "spring.datasource.password=postgres",
        "spring.datasource.hikari.connection-timeout=1000",
        "spring.datasource.hikari.initialization-fail-timeout=-1",
        "spring.sql.init.mode=never",
        "spring.rabbitmq.listener.simple.auto-startup=false"
})
class ApplicationContextStartupTest {

    @Autowired private ApplicationContext context;

    @Test void multipartAndKnowledgeUploadLimitsAgreeAtTwentyMb() {
        var multipart = context.getBean(jakarta.servlet.MultipartConfigElement.class);
        assertEquals(20L * 1024 * 1024, multipart.getMaxFileSize());
        assertEquals(22L * 1024 * 1024, multipart.getMaxRequestSize());
        assertEquals(20L * 1024 * 1024, context.getEnvironment().getProperty("kb.max-file-size", Long.class));
    }

    @Test
    void fullContextResolvesEveryProductionComponentAndConfiguration() {
        assertNotNull(context.getBean(ChatApplicationService.class), "聊天用例未装配");
        assertNotNull(context.getBean(AgentExecutionService.class), "统一执行入口未装配");
        assertNotNull(context.getBean(AgentArmoryService.class), "装配链未装配");
        assertNotNull(context.getBean(KnowledgeAnswerService.class), "知识库回答核心未装配");
        assertNotNull(context.getBean(UsageCollector.class));
        assertNotNull(context.getBean(AuthService.class));
        assertNotNull(context.getBean(IngestionService.class));
        assertNotNull(context.getBean(RabbitIngestionAdapter.class));
        assertNotNull(context.getBean(AesSecretCipher.class));
        assertNotNull(context.getBean(IngestionListener.class));
        assertNotNull(context.getBean(IngestionScheduler.class));
        assertNotNull(context.getBean(LoginTokenCleanupScheduler.class));
        assertNotNull(context.getBean(LlmKeyMigrationRunner.class));
        assertNotNull(context.getBean(ChatController.class));
        assertNotNull(context.getBean(SpaForwardController.class));
        assertNotNull(context.getBean(AuthTokenInterceptor.class));
        assertNotNull(context.getBean(cn.ray.runtime.config.web.WebMvcConfig.class));
        assertNotNull(context.getBean(cn.ray.runtime.config.messaging.IngestionMessagingConfig.class));
    }

    @Test
    void movedPortsResolveToTheInfrastructureAdapters() {
        assertInstanceOf(DocumentRepositoryAdapter.class, context.getBean(DocumentRepository.class));
        assertInstanceOf(MessageRepositoryAdapter.class, context.getBean(MessageRepository.class));
    }

    @Test
    void everyScannedConfigurationAndControllerIsRegisteredAsABean() {
        List<String> missing = new ArrayList<>();
        for (String name : scanned("cn.ray.runtime.config", org.springframework.context.annotation.Configuration.class)) {
            if (!registered(name)) missing.add(name);
        }
        for (String name : scanned("cn.ray.runtime.trigger", RestController.class)) {
            if (!registered(name)) missing.add(name);
        }
        for (String name : scanned("cn.ray.runtime.trigger", Controller.class)) {
            if (!registered(name)) missing.add(name);
        }
        assertTrue(missing.isEmpty(), "组件扫描未覆盖：" + missing);
    }

    @Test
    void everyScannedServiceComponentIsRegisteredAsABean() {
        List<String> missing = new ArrayList<>();
        for (String pkg : new String[]{"cn.ray.application", "cn.ray.domain", "cn.ray.runtime.infrastructure", "cn.ray.runtime.trigger"}) {
            for (Class<? extends java.lang.annotation.Annotation> stereotype : List.of(Service.class, Repository.class, Component.class)) {
                for (String name : scanned(pkg, stereotype)) {
                    if (!registered(name)) missing.add(name);
                }
            }
        }
        assertTrue(missing.isEmpty(), "组件扫描未覆盖：" + missing);
    }

    @Test
    void legacyConfigurationAndAdapterPackagesAreGone() {
        assertEquals(1, context.getBeansOfType(cn.ray.runtime.config.agent.AgentConfig.class).size(),
                "AgentConfig 应当只有一个实例");
        assertTrue(registered("cn.ray.runtime.config.agent.AgentConfig"));
        assertFalse(registered("cn.ray.runtime.config.AgentConfig"), "旧 AgentConfig 仍在容器里");
        assertFalse(registered("cn.ray.identity.adapter.UserRepositoryImpl"), "旧身份适配器包仍在容器里");
    }

    private boolean registered(String className) {
        Class<?> type;
        try {
            type = Class.forName(className);
        } catch (ClassNotFoundException absent) {
            return false;
        }
        return context.getBeanNamesForType(type).length > 0;
    }

    /** 只读元数据扫描：不实例化，用于枚举"应该被容器接管"的类。 */
    private static Set<String> scanned(String basePackage, Class<? extends java.lang.annotation.Annotation> annotation) {
        var scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(annotation));
        return scanner.findCandidateComponents(basePackage).stream()
                .map(definition -> definition.getBeanClassName())
                .collect(Collectors.toSet());
    }
}
