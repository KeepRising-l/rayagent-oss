package cn.ray.application.agent.service;

import cn.ray.application.agent.context.AgentPersona;
import cn.ray.application.agent.context.ConversationContextService;
import cn.ray.application.agent.memory.MemoryRepository;
import cn.ray.application.agent.memory.MemoryService;
import cn.ray.application.agent.route.ChatIntentRouter;
import cn.ray.application.agent.tool.MemorySaveTool;

import cn.ray.application.content.MessageContent;
import cn.ray.application.agent.model.LlmOverride;
import cn.ray.application.usage.service.UsageCapturingModelPort;
import cn.ray.domain.agent.adapter.port.ModelPort;
import cn.ray.domain.agent.adapter.port.WebFetchPort;
import cn.ray.domain.agent.adapter.port.WebSearchPort;
import cn.ray.domain.agent.model.entity.ArmoryRequest;
import cn.ray.domain.agent.model.entity.PreparedAgent;
import cn.ray.domain.agent.model.enums.AgentExecutionType;
import cn.ray.domain.agent.model.valobj.ModelConfig;
import cn.ray.domain.agent.service.armory.AgentArmoryService;
import cn.ray.domain.agent.service.execution.CancellationSignal;
import cn.ray.domain.agent.service.react.ReactLoopAgent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import cn.ray.domain.agent.service.react.ContextWindow;
import cn.ray.domain.agent.model.message.ModelMessage;

import java.util.List;

/** 准备已授权的上下文、记忆和应用工具，再交给 domain 装配链。 */
@RequiredArgsConstructor
@Slf4j
public class AgentChatService {
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();
    public record Prepared(PreparedAgent.Chat runtime, UsageCapturingModelPort usage, MemorySaveTool memoryTool,
                           java.util.List<WebSearchPort.WebSearchHit> searchHits,
                           java.util.List<WebSearchPort.SearchImage> searchImages,
                           cn.ray.domain.agent.service.tool.RagSearchTool ragTool) {
        public Prepared(PreparedAgent.Chat runtime, UsageCapturingModelPort usage, MemorySaveTool memoryTool,
                        List<WebSearchPort.WebSearchHit> searchHits) {
            this(runtime, usage, memoryTool, searchHits, List.of(), null);
        }
        public Prepared(PreparedAgent.Chat runtime, UsageCapturingModelPort usage, MemorySaveTool memoryTool,
                        List<WebSearchPort.WebSearchHit> searchHits,
                        List<WebSearchPort.SearchImage> searchImages) {
            this(runtime, usage, memoryTool, searchHits, searchImages, null);
        }
        public ReactLoopAgent agent() { return runtime.agent(); }
        public String checkedResponse(String generated) {
            if (memoryTool == null) {
                if (generated == null || generated.startsWith("错误: ")) return generated;
                var cards = new java.util.ArrayList<java.util.Map<String, Object>>();
                var seen = new java.util.HashSet<String>();
                for (var hit : searchHits) {
                    if (cards.size() >= 5) break;
                    if (hit.url() == null || hit.title() == null || !seen.add(hit.url())) continue;
                    var card = new java.util.LinkedHashMap<String, Object>();
                    card.put("id", "source-" + cards.size()); card.put("type", "link_card");
                    card.put("source", "web_search");
                    card.put("url", hit.url()); card.put("title", hit.title().substring(0, Math.min(500, hit.title().length())));
                    if (MessageContent.valid(JSON.valueToTree(card))) cards.add(card);
                }
                var images = new java.util.ArrayList<java.util.Map<String, Object>>();
                seen.clear();
                for (var image : searchImages) {
                    if (images.size() >= 6) break;
                    if (!seen.add(image.url()) || generated.contains(image.url())) continue;
                    var item = java.util.Map.<String, Object>of("url", image.url(), "alt", image.description());
                    var block = java.util.Map.<String, Object>of("id", "search-image", "type", "image", "url", image.url(), "alt", image.description());
                    if (MessageContent.valid(JSON.valueToTree(block))) images.add(item);
                }
                if (!images.isEmpty()) cards.add(java.util.Map.of("id", "search-images", "type", "image_gallery", "images", images));
                return cards.isEmpty() ? generated : generated + MessageContent.fence(cards);
            }
            return memoryTool.saved() == null
                    ? "这次没有成功保存记忆，请在设置的「长期记忆」中保存或重试。"
                    : "已保存记忆：" + memoryTool.saved().content();
        }
    }
    private final ModelPort modelPort;
    private final WebSearchPort webSearchPort;
    private final MemoryService memories;
    private final ConversationContextService contexts;
    private final int contextWindowTokens;
    private final AgentArmoryService armory;
    private final cn.ray.application.assistant.AssistantProfileService profiles;
    private final cn.ray.application.admin.service.SystemConfigService systemConfigService;
    private final WebFetchPort webFetchPort;

    public AgentChatService(ModelPort models, WebSearchPort search, MemoryService memories,
                            ConversationContextService contexts, int window, AgentArmoryService armory) {
        this(models, search, memories, contexts, window, armory, null, null, null);
    }

    public AgentChatService(ModelPort models, WebSearchPort search, MemoryService memories,
                            ConversationContextService contexts, int window, AgentArmoryService armory,
                            cn.ray.application.assistant.AssistantProfileService profiles) {
        this(models, search, memories, contexts, window, armory, profiles, null, null);
    }

    public AgentChatService(ModelPort models, WebSearchPort search, MemoryService memories,
                            ConversationContextService contexts, int window, AgentArmoryService armory,
                            cn.ray.application.assistant.AssistantProfileService profiles,
                            cn.ray.application.admin.service.SystemConfigService systemConfigService) {
        this(models, search, memories, contexts, window, armory, profiles, systemConfigService, null);
    }

    public Prepared prepare(long userId, long sessionId, long currentMessageId, String message,
                            ChatIntentRouter.Route route, LlmOverride llm, CancellationSignal cancellation) {
        return prepare(userId, sessionId, currentMessageId, message, route, llm, cancellation, false);
    }

    public Prepared prepare(long userId, long sessionId, long currentMessageId, String message,
                            ChatIntentRouter.Route route, LlmOverride llm, CancellationSignal cancellation,
                            boolean fastReply) {
        var searchHits = new java.util.concurrent.CopyOnWriteArrayList<WebSearchPort.WebSearchHit>();
        var searchImages = new java.util.concurrent.CopyOnWriteArrayList<WebSearchPort.SearchImage>();
        WebSearchPort capturingSearch = new WebSearchPort() {
            public List<WebSearchHit> search(String query, int limit) {
                var hits = webSearchPort.search(query, limit);
                searchHits.addAll(hits);
                return hits;
            }
            public SearchResult search(String query, int limit, boolean includeImages) {
                var response = webSearchPort.search(query, limit, includeImages);
                searchHits.addAll(response.results());
                searchImages.addAll(response.images());
                return response;
            }
        };
        boolean memoryToolEnabled = systemConfigService == null || systemConfigService.isToolEnabled("memory_save");
        boolean webSearchToolEnabled = systemConfigService == null || systemConfigService.isToolEnabled("web_search");
        String explicit = memoryToolEnabled ? MemorySaveTool.requestedContent(message) : null;
        if (explicit == null && route != ChatIntentRouter.Route.DIRECT && route != ChatIntentRouter.Route.AUTO && route != ChatIntentRouter.Route.AGENT) {
            throw new IllegalArgumentException("普通 Agent 入口不处理知识库或澄清分支");
        }
        MemorySaveTool memoryTool = explicit == null ? null : new MemorySaveTool(memories, userId, sessionId, explicit);
        ModelConfig settings = ModelConfig.builder().baseUrl(llm.baseUrl()).apiKey(llm.apiKey()).model(llm.model()).build();
        UsageCapturingModelPort usage = new UsageCapturingModelPort(modelPort);
        if (cancellation instanceof cn.ray.domain.agent.service.execution.ExecutionCancellation executionCancellation) {
            executionCancellation.attachUsageListener(usage::recordUsage);
        }
        boolean quick = fastReply && explicit == null
                && (route == ChatIntentRouter.Route.DIRECT || route == ChatIntentRouter.Route.AUTO);
        ConversationContextService.Prepared context = quick
                ? contexts.prepare(userId, sessionId, currentMessageId,
                    contextWindowTokens - settings.getMaxTokens(), llm, cancellation, false)
                : contexts.prepare(userId, sessionId, currentMessageId,
                    contextWindowTokens - settings.getMaxTokens(), llm, cancellation);
        List<String> memoryEntries = List.of();
        if (explicit == null) {
            memoryEntries = (AgentPersona.isIntroduction(message)
                    ? memories.list(userId).stream().limit(4).toList()
                    : memories.relevant(userId, message, !quick)).stream().map(MemoryRepository.Entry::content).toList();
        }
        log.info("[AgentContext] stage=prepare session={} route={} model={} estimateUnit=ESTIMATED_TOKENS historyCount={} historyTokens={} currentQuestionTokens={} summarize={}",
                sessionId, route, ContextWindow.safeModelName(llm.model()), context.history().size(),
                ContextWindow.estimateMessages(context.history().stream().map(item -> ModelMessage.builder()
                        .role(item.getRole()).content(item.getContent()).build()).toList()),
                ContextWindow.estimateText(message), !quick);
        boolean enableSearch = explicit == null && webSearchToolEnabled
                && (route == ChatIntentRouter.Route.AGENT || route == ChatIntentRouter.Route.AUTO);
        PreparedAgent.Chat prepared = (PreparedAgent.Chat) armory.assemble(ArmoryRequest.builder()
                .type(AgentExecutionType.REACT).userId(userId).modelSettings(settings).modelPort(usage)
                .webSearchPort(capturingSearch).webFetchPort(enableSearch ? webFetchPort : null)
                .searchEnabled(enableSearch)
                .authorizedMemoryContent(explicit).memoryTool(memoryTool).fastReply(quick)
                .contextWindowTokens(contextWindowTokens).personaPrompt(AgentPersona.prompt(profiles == null ? null : profiles.get(userId).name()))
                .outputInstructions(MessageContent.PROMPT).summary(context.summary()).memories(memoryEntries)
                .history(context.history()).cancellation(cancellation).build());
        return new Prepared(prepared, usage, memoryTool, searchHits, searchImages, null);
    }

    /**
     * 装配多跳 Agentic RAG 执行链路（仅含私域 rag_search + kb_read_neighbor，严禁混入任何公网搜索/抓取端口）。
     */
    public Prepared prepareAgenticRag(long userId, long sessionId, long currentMessageId, String message,
                                      java.util.Collection<String> scopeTags, LlmOverride llm,
                                      CancellationSignal cancellation,
                                      cn.ray.domain.knowledge.service.rag.HybridRetriever retriever,
                                      cn.ray.domain.knowledge.adapter.port.ChunkRerankPort reranker,
                                      cn.ray.domain.knowledge.adapter.port.DocumentReadPort documentReadPort,
                                      int candidateK, double minScore) {
        ModelConfig settings = ModelConfig.builder().baseUrl(llm.baseUrl()).apiKey(llm.apiKey()).model(llm.model()).build();
        UsageCapturingModelPort usage = new UsageCapturingModelPort(modelPort);
        if (cancellation instanceof cn.ray.domain.agent.service.execution.ExecutionCancellation executionCancellation) {
            executionCancellation.attachUsageListener(usage::recordUsage);
        }
        ConversationContextService.Prepared context = contexts.prepare(
                userId, sessionId, currentMessageId,
                contextWindowTokens - settings.getMaxTokens(), llm, cancellation);

        var ragTool = new cn.ray.domain.agent.service.tool.RagSearchTool(
                retriever, reranker, scopeTags, candidateK, minScore);
        var neighborTool = documentReadPort == null ? null
                : new cn.ray.domain.agent.service.tool.KbReadNeighborTool(documentReadPort, scopeTags, ragTool);

        log.info("[AgentContext] stage=prepare route=AGENTIC_RAG session={} model={} historyCount={}",
                sessionId, ContextWindow.safeModelName(llm.model()), context.history().size());

        PreparedAgent.Chat prepared = (PreparedAgent.Chat) armory.assemble(ArmoryRequest.builder()
                .type(AgentExecutionType.REACT).userId(userId).modelSettings(settings).modelPort(usage)
                .searchEnabled(false).ragTool(ragTool).neighborTool(neighborTool).scopeTags(scopeTags)
                .contextWindowTokens(contextWindowTokens)
                .personaPrompt(AgentPersona.prompt(profiles == null ? null : profiles.get(userId).name()))
                .outputInstructions(MessageContent.PROMPT).summary(context.summary())
                .history(context.history()).cancellation(cancellation).build());
        return new Prepared(prepared, usage, null, List.of(), List.of(), ragTool);
    }
}
