package cn.ray.runtime.config.agent;

import cn.ray.application.agent.context.ContextSummaryRepository;
import cn.ray.application.agent.context.ConversationContextService;
import cn.ray.application.agent.lifecycle.FinalizeNode;
import cn.ray.application.agent.memory.MemoryRepository;
import cn.ray.application.agent.memory.MemoryService;
import cn.ray.application.agent.route.ChatIntentRouter;
import cn.ray.application.agent.service.AgentChatService;
import cn.ray.application.agent.service.ChatApplicationService;
import cn.ray.application.identity.service.AuthService;
import cn.ray.application.kb.port.EmbeddingPort;
import cn.ray.application.kb.service.answer.KbChatService;
import cn.ray.application.session.service.SessionService;
import cn.ray.application.tag.TagService;
import cn.ray.application.usage.service.UsageCollector;
import cn.ray.domain.agent.adapter.port.ModelPort;
import cn.ray.domain.agent.adapter.port.WebFetchPort;
import cn.ray.domain.agent.adapter.port.WebSearchPort;
import cn.ray.domain.agent.service.armory.AgentArmoryService;
import cn.ray.domain.agent.service.armory.factory.DefaultArmoryFactory;
import cn.ray.domain.agent.service.execution.AgentExecutionService;
import cn.ray.domain.agent.service.execution.dispatcher.ExecutionDispatcher;
import cn.ray.domain.agent.service.execution.node.ExecutionLifecycleNode;
import cn.ray.domain.agent.service.execution.node.knowledge.KnowledgeExecutionNode;
import cn.ray.domain.agent.service.execution.node.ReactExecutionNode;
import cn.ray.domain.agent.service.react.ContextWindow;
import cn.ray.domain.agent.service.tool.InMemoryToolRegistry;
import cn.ray.domain.agent.service.tool.WebSearchTool;
import cn.ray.domain.knowledge.adapter.port.DocumentReadPort;
import cn.ray.domain.knowledge.service.answer.KnowledgeAnswerService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 按功能装配依赖，运行状态仍由请求独立持有。 */
@Configuration

public class AgentConfig {
    /** 统一运行入口的默认预算，配置错误在启动时明确失败。 */
    @Value("${agent.execution.max-model-calls:10}")
    private int maxModelCalls = 10;
    @Value("${agent.execution.max-tool-calls:6}")
    private int maxToolCalls = 6;
    @Value("${agent.execution.timeout-seconds:90}")
    private long executionTimeoutSeconds = 90;
    @Bean
    public ChatIntentRouter chatIntentRouter(
            @org.springframework.beans.factory.annotation.Autowired(required = false) cn.ray.application.admin.service.SystemConfigService systemConfigService) {
        return new ChatIntentRouter(systemConfigService);
    }

    @Bean
    public MemoryService memoryService(EmbeddingPort embeddingPort, MemoryRepository repository) {
        return new MemoryService(repository, embeddingPort);
    }

    @Bean
    public ConversationContextService conversationContextService(ModelPort modelPort, SessionService sessions,
                                                                 ContextSummaryRepository summaries,
                                                                 cn.ray.application.attachment.ChatAttachmentService attachments) {
        return new ConversationContextService(sessions, summaries, modelPort, attachments);
    }

    /**
     * 上下文输入预算（Token 量纲）。
     *
     * <p>{@link cn.ray.domain.agent.service.react.ContextWindow} 按 Unicode 码点分段保守估算本地 Token
     * （ASCII 约 4 字符/Token，CJK 中文 1 字符/Token，Emoji 1.5 Token/码点）。
     */
    @Bean
    public AgentChatService agentChatService(ModelPort modelPort, WebSearchPort webSearch, MemoryService memories,
                                            ConversationContextService contexts,
                                            @Value("${agent.context-window-tokens:131072}") int contextWindowTokens,
                                            AgentArmoryService armory,
                                            cn.ray.application.assistant.AssistantProfileService profiles,
                                            @org.springframework.beans.factory.annotation.Autowired(required = false) cn.ray.application.admin.service.SystemConfigService systemConfigService,
                                            @org.springframework.beans.factory.annotation.Autowired(required = false) WebFetchPort webFetchPort) {
        return new AgentChatService(modelPort, webSearch, memories, contexts, contextWindowTokens, armory, profiles, systemConfigService, webFetchPort);
    }

    @Bean
    public InMemoryToolRegistry toolRegistry(WebSearchPort webSearchPort) {
        InMemoryToolRegistry registry = new InMemoryToolRegistry();
        registry.register(new WebSearchTool(webSearchPort));
        return registry;
    }

    @Bean
    public DefaultArmoryFactory defaultArmoryFactory(KnowledgeAnswerService answers) {
        // 插件运行尚未启用；以后在此提供按注册名索引的插件，运行实例不注册到容器。
        return new DefaultArmoryFactory(answers, java.util.Map.of());
    }

    @Bean
    public AgentArmoryService agentArmoryService(DefaultArmoryFactory factory) {
        return new AgentArmoryService(factory);
    }

    @Bean
    public AgentExecutionService agentExecutionService() {
        return new AgentExecutionService(new ExecutionDispatcher(new ReactExecutionNode(), new KnowledgeExecutionNode()),
                new ExecutionLifecycleNode(), new cn.ray.domain.agent.service.execution.ExecutionLimits(
                        maxModelCalls, maxToolCalls, java.time.Duration.ofSeconds(executionTimeoutSeconds)));
    }

    @Bean
    public FinalizeNode chatFinalizeNode(SessionService sessions, UsageCollector usage) {
        return new FinalizeNode(sessions, usage);
    }

    @Bean
    public ChatApplicationService chatApplicationService(AgentChatService agents, KbChatService knowledge,
            ChatIntentRouter router, DocumentReadPort documents, SessionService sessions, TagService tags,
            AuthService auth, AgentExecutionService executions, FinalizeNode finalizer,
            @org.springframework.beans.factory.annotation.Qualifier("chatExecutor") java.util.concurrent.Executor executor,
            cn.ray.application.attachment.ChatAttachmentService attachments,
            @org.springframework.beans.factory.annotation.Autowired(required = false) cn.ray.application.admin.service.SystemConfigService systemConfigService,
            @org.springframework.beans.factory.annotation.Autowired(required = false) cn.ray.domain.knowledge.service.rag.HybridRetriever hybridRetriever,
            @org.springframework.beans.factory.annotation.Autowired(required = false) cn.ray.domain.knowledge.adapter.port.ChunkRerankPort chunkReranker,
            @Value("${rag.agentic.enabled:true}") boolean agenticRagEnabled,
            @Value("${rag.search.candidate-k:12}") int ragCandidateK,
            @Value("${rag.search.min-score:0.45}") double ragMinScore) {
        return new ChatApplicationService(agents, knowledge, router, documents, sessions, tags, auth, executions,
                finalizer, executor, attachments, systemConfigService, hybridRetriever, chunkReranker,
                agenticRagEnabled, ragCandidateK, ragMinScore);
    }
}
