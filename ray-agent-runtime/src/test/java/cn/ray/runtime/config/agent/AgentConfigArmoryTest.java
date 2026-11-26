package cn.ray.runtime.config.agent;

import cn.ray.application.agent.memory.MemoryRepository;
import cn.ray.application.agent.context.ContextSummaryRepository;
import cn.ray.application.agent.service.ChatApplicationService;
import cn.ray.application.agent.service.AgentChatService;
import cn.ray.application.kb.ingestion.IngestionTaskRepository;
import cn.ray.application.usage.port.UsageRepository;
import cn.ray.application.session.port.SessionRepository;
import cn.ray.application.session.port.MessageRepository;
import cn.ray.application.kb.port.KeywordIndexPort;
import cn.ray.application.interview.port.InterviewRepository;
import cn.ray.application.kb.port.EmbeddingPort;
import cn.ray.application.kb.port.DocumentRepository;
import cn.ray.application.kb.port.DocumentParserPort;
import cn.ray.application.kb.port.DocumentChunkRepository;
import cn.ray.application.kb.service.answer.KbChatService;
import cn.ray.application.identity.service.AuthService;
import cn.ray.application.tag.DocumentTagRepository;
import cn.ray.application.tag.TagAliasRepository;
import cn.ray.domain.agent.adapter.port.ModelPort;
import cn.ray.domain.agent.adapter.port.WebSearchPort;
import cn.ray.domain.agent.model.entity.ArmoryRequest;
import cn.ray.domain.agent.model.entity.PreparedAgent;
import cn.ray.domain.agent.model.enums.AgentExecutionType;
import cn.ray.domain.agent.model.valobj.ModelConfig;
import cn.ray.domain.agent.service.armory.AgentArmoryService;
import cn.ray.domain.knowledge.adapter.port.KeywordSearchPort;
import cn.ray.domain.knowledge.adapter.port.KnowledgeSearchPort;
import cn.ray.domain.knowledge.adapter.port.DocumentReadPort;
import cn.ray.domain.knowledge.service.answer.KnowledgeAnswerService;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 只加载实际 AgentConfig，所有外部端口为替身，不启动数据库或调用模型。 */
class AgentConfigArmoryTest {
    @Test
    void actualConfigurationWiresApplicationArmoryAndKnowledgeWithoutExternalCalls() {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource(
                    "execution-test", Map.of("agent.execution.max-model-calls", "2", "agent.execution.max-tool-calls", "0",
                    "agent.execution.timeout-seconds", "5")));
            Class<?>[] ports = {KnowledgeSearchPort.class, KeywordSearchPort.class, ModelPort.class,
                    WebSearchPort.class, DocumentParserPort.class, EmbeddingPort.class, DocumentRepository.class,
                    DocumentChunkRepository.class, MemoryRepository.class, ContextSummaryRepository.class,
                    SessionRepository.class, MessageRepository.class, UsageRepository.class, InterviewRepository.class,
                    DocumentTagRepository.class, TagAliasRepository.class, KeywordIndexPort.class,
                    IngestionTaskRepository.class, TransactionTemplate.class, DocumentReadPort.class, AuthService.class,
                    cn.ray.application.attachment.ChatAttachmentStore.class,
                    cn.ray.application.kb.port.DocumentMetaPort.class,
                    cn.ray.application.assistant.AssistantProfileService.class};
            for (Class<?> port : ports) register(context, port);
            context.register(AgentConfig.class, cn.ray.runtime.config.knowledge.KnowledgeConfig.class,
                    cn.ray.runtime.config.session.SessionConfig.class, cn.ray.runtime.config.usage.UsageConfig.class,
                    cn.ray.runtime.config.interview.InterviewConfig.class, cn.ray.runtime.config.executor.ChatExecutorConfig.class,
                    cn.ray.runtime.config.session.ChatAttachmentConfig.class,
                    cn.ray.application.kb.service.rag.ChunkReranker.class);
            context.refresh();

            assertNotNull(context.getBean(AgentChatService.class));
            assertNotNull(context.getBean(KbChatService.class));
            assertNotNull(context.getBean(ChatApplicationService.class));
            var limits = context.getBean(cn.ray.domain.agent.service.execution.AgentExecutionService.class).newControl().limits();
            assertEquals(2, limits.maxModelCalls());
            assertEquals(0, limits.maxToolCalls());
            assertEquals(java.time.Duration.ofSeconds(5), limits.timeout());
            var prepared = (PreparedAgent.Knowledge) context.getBean(AgentArmoryService.class).assemble(
                    ArmoryRequest.builder().type(AgentExecutionType.RAG).userId(7L)
                            .modelSettings(ModelConfig.builder().model("test").build()).build());
            assertSame(context.getBean(KnowledgeAnswerService.class), prepared.answers());
            verifyNoInteractions(context.getBean(ModelPort.class), context.getBean(KnowledgeSearchPort.class),
                    context.getBean(KeywordSearchPort.class), context.getBean(WebSearchPort.class));
        }
    }
    private static <T> void register(AnnotationConfigApplicationContext context, Class<T> type) {
        context.registerBean(type, () -> mock(type));
    }
}
