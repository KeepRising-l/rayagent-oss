package cn.ray.domain.agent.service.armory;

import cn.ray.domain.agent.adapter.port.ModelPort;
import cn.ray.domain.agent.adapter.port.WebSearchPort;
import cn.ray.domain.agent.model.entity.ArmoryRequest;
import cn.ray.domain.agent.model.entity.PreparedAgent;
import cn.ray.domain.agent.model.enums.AgentExecutionType;
import cn.ray.domain.agent.model.message.ChatMessage;
import cn.ray.domain.agent.model.message.ModelChunk;
import cn.ray.domain.agent.model.message.ModelMessage;
import cn.ray.domain.agent.model.valobj.ModelConfig;
import cn.ray.domain.agent.service.armory.factory.DefaultArmoryFactory;
import cn.ray.domain.agent.service.plugin.AgentPlugin;
import cn.ray.domain.agent.service.react.ReactLoopAgent;
import cn.ray.domain.agent.service.tool.RagSearchTool;
import cn.ray.domain.agent.service.tool.Tool;
import cn.ray.domain.knowledge.adapter.port.ChunkRerankPort;
import cn.ray.domain.knowledge.model.valobj.KnowledgeChunk;
import cn.ray.domain.knowledge.service.answer.KnowledgeAnswerService;
import cn.ray.domain.knowledge.service.answer.KnowledgeCancellation;
import cn.ray.domain.knowledge.service.rag.CitationAssembler;
import cn.ray.domain.knowledge.service.rag.HybridRetriever;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AgentArmoryServiceTest {
    @Test
    void chatAssemblyDefersExecutionAndCopiesSettingsAndHistory() throws Exception {
        ModelPort model = mock(ModelPort.class);
        WebSearchPort search = mock(WebSearchPort.class);
        ModelConfig input = ModelConfig.builder().model("first").apiKey("first-key").build();
        List<ChatMessage> history = new ArrayList<>(List.of(ChatMessage.builder().role("user").content("历史").build()));
        PreparedAgent.Chat prepared = (PreparedAgent.Chat) service(null).assemble(chat(model).modelSettings(input)
                .webSearchPort(search).fastReply(true).personaPrompt("产品身份").summary("对话摘要")
                .memories(List.of("学习偏好")).history(history).build());
        verifyNoInteractions(model, search);
        input.setApiKey("changed-after-assembly");
        history.add(ChatMessage.builder().role("user").content("不应进入已装配历史").build());
        List<ModelConfig> calls = new CopyOnWriteArrayList<>();
        List<List<ModelMessage>> inputs = new CopyOnWriteArrayList<>();
        script(model, calls, inputs);

        try (var agent = prepared.agent()) { assertEquals("回答", agent.send("问题").get(5, TimeUnit.SECONDS)); }

        assertEquals("first-key", calls.get(0).getApiKey());
        assertTrue(calls.get(0).isFastReply());
        assertTrue(calls.get(0).getTools().isEmpty());
        assertTrue(calls.get(0).getSystemPrompt().contains("产品身份"));
        assertTrue(calls.get(0).getSystemPrompt().contains("对话摘要"));
        assertTrue(calls.get(0).getSystemPrompt().contains("学习偏好"));
        assertEquals(List.of("历史", "问题"), inputs.get(0).stream().map(ModelMessage::getContent).toList());
    }

    @Test
    void memoryWriteExcludesSearchEvenWhenSearchWasRequested() throws Exception {
        ModelPort model = mock(ModelPort.class);
        WebSearchPort search = mock(WebSearchPort.class);
        Tool memory = mock(Tool.class);
        when(memory.name()).thenReturn("memory_save");
        var prepared = (PreparedAgent.Chat) service(null).assemble(chat(model).searchEnabled(true)
                .webSearchPort(search).authorizedMemoryContent("明确授权原文").memoryTool(memory)
                .fastReply(true).outputInstructions("普通内容协议").memories(List.of("不能带入的记忆")).build());
        List<ModelConfig> calls = new CopyOnWriteArrayList<>();
        script(model, calls, new CopyOnWriteArrayList<>());
        try (var agent = prepared.agent()) { agent.send("记住").get(5, TimeUnit.SECONDS); }

        assertEquals(List.of("memory_save"), calls.get(0).getTools().stream().map(s -> s.getName()).toList());
        assertFalse(calls.get(0).isFastReply());
        assertTrue(calls.get(0).getSystemPrompt().contains("明确授权原文"));
        assertFalse(calls.get(0).getSystemPrompt().contains("普通内容协议"));
        assertFalse(calls.get(0).getSystemPrompt().contains("不能带入的记忆"));
        verifyNoInteractions(search);
    }

    @Test
    void searchCapabilityIsIndependentOfQuickReplyPreference() throws Exception {
        ModelPort model = mock(ModelPort.class);
        WebSearchPort search = mock(WebSearchPort.class);
        var prepared = (PreparedAgent.Chat) service(null).assemble(chat(model)
                .searchEnabled(true).webSearchPort(search).fastReply(true).build());
        verifyNoInteractions(model, search);
        List<ModelConfig> calls = new CopyOnWriteArrayList<>();
        script(model, calls, new CopyOnWriteArrayList<>());
        try (var agent = prepared.agent()) { agent.send("问题").get(5, TimeUnit.SECONDS); }
        assertEquals(List.of("web_search"), calls.get(0).getTools().stream().map(s -> s.getName()).toList());
        assertTrue(calls.get(0).isFastReply());
        verifyNoInteractions(search);
    }

    @Test
    void agenticRagExecutesMultiHopHybridRetrievalAndCollectsCitations() throws Exception {
        KnowledgeChunk hop1Chunk = KnowledgeChunk.builder()
                .chunkId(101L).documentId(11L).documentTitle("Redisson架构笔记.md")
                .chunkIndex(0).chunkType("section")
                .content("【第一章 分布式锁 > 1.1 看门狗机制】\nRedisson 看门狗后台续期参数见配置项 lock_watchdog_timeout_ms。")
                .similarity(0.88).keywordScore(0.92).build();
        KnowledgeChunk hop2Chunk = KnowledgeChunk.builder()
                .chunkId(202L).documentId(12L).documentTitle("线上核心参数配置表.md")
                .chunkIndex(3).chunkType("section")
                .content("【第二章 缓存参数 > 2.3 锁超时】\nlock_watchdog_timeout_ms 默认值为 30000 毫秒，每 10000 毫秒续期一次。")
                .similarity(0.91).keywordScore(1.0).build();

        try (HybridRetriever hybrid = new HybridRetriever(
                (q, topK, minScore, uid, scopes) -> q.contains("lock_watchdog_timeout_ms") ? List.of(hop2Chunk) : List.of(hop1Chunk),
                (q, topK, uid, scopes) -> q.contains("lock_watchdog_timeout_ms") ? List.of(hop2Chunk) : List.of(hop1Chunk)
        )) {
            ChunkRerankPort reranker = (chunks, q, topK) -> chunks.stream().limit(topK).toList();
            RagSearchTool ragTool = new RagSearchTool(hybrid, reranker, List.of("后端"), 10, 0.4);

            ModelPort model = mock(ModelPort.class);
            AtomicInteger stepCounter = new AtomicInteger(0);
            List<ModelConfig> configs = new CopyOnWriteArrayList<>();
            when(model.stream(any(), anyList())).thenAnswer(inv -> {
                configs.add(inv.getArgument(0));
                int step = stepCounter.incrementAndGet();
                return (Flow.Publisher<ModelChunk>) subscriber -> subscriber.onSubscribe(new Flow.Subscription() {
                    public void request(long n) {
                        if (step == 1) {
                            subscriber.onNext(ModelChunk.builder()
                                    .toolCalls(List.of(ChatMessage.ToolCall.builder()
                                            .id("call-hop-1")
                                            .name("rag_search")
                                            .arguments("{\"query\":\"Redisson 看门狗续期参数\",\"topK\":3}")
                                            .build()))
                                    .finishReason("tool_calls")
                                    .build());
                        } else if (step == 2) {
                            subscriber.onNext(ModelChunk.builder()
                                    .toolCalls(List.of(ChatMessage.ToolCall.builder()
                                            .id("call-hop-2")
                                            .name("rag_search")
                                            .arguments("{\"query\":\"lock_watchdog_timeout_ms 默认值\",\"topK\":3}")
                                            .build()))
                                    .finishReason("tool_calls")
                                    .build());
                        } else {
                            subscriber.onNext(ModelChunk.builder()
                                    .content("看门狗参数 lock_watchdog_timeout_ms 默认值为 30000 毫秒，每 10000 毫秒续期一次。")
                                    .finishReason("stop")
                                    .build());
                        }
                        subscriber.onComplete();
                    }
                    public void cancel() {}
                });
            });

            PreparedAgent.Chat prepared = (PreparedAgent.Chat) service(null).assemble(
                    chat(model).ragTool(ragTool).scopeTags(List.of("后端")).build());

            try (var agent = prepared.agent()) {
                String answer = agent.send("Redisson 看门狗的续期参数名和默认值分别是多少？").get(5, TimeUnit.SECONDS);
                assertTrue(answer.contains("30000"));
            }

            assertEquals(3, stepCounter.get(), "Agentic RAG 应完成第1跳检索 -> 第2跳追查 -> 最终总结共 3 步");
            assertEquals(List.of("rag_search"), configs.get(0).getTools().stream().map(s -> s.getName()).toList());
            assertTrue(configs.get(0).getSystemPrompt().contains("rag_search"));

            List<KnowledgeChunk> collected = ragTool.collectedChunks();
            assertEquals(2, collected.size(), "两跳命中的不同文档分块应按序去重归集");
            CitationAssembler.AssemblyResult citations = new CitationAssembler().assemble(collected);
            assertEquals(2, citations.citations().size());
            assertEquals("Redisson架构笔记.md", citations.citations().get(0).documentTitle());
            assertEquals("线上核心参数配置表.md", citations.citations().get(1).documentTitle());
        }
    }

    @Test
    void ragAssemblySnapshotsScopeAndDoesNotCallKnowledgeService() {
        KnowledgeAnswerService answers = mock(KnowledgeAnswerService.class);
        List<String> scope = new ArrayList<>(List.of("Java"));
        ModelConfig settings = ModelConfig.builder().model("kb").apiKey("request-key").systemPrompt("旧指令").build();
        var prepared = (PreparedAgent.Knowledge) service(answers).assemble(ArmoryRequest.builder()
                .type(AgentExecutionType.RAG).userId(7L).modelSettings(settings).scopeTags(scope)
                .outputInstructions("输出协议").build());
        scope.add("不应扩大范围");
        settings.setApiKey("changed");

        verifyNoInteractions(answers);
        assertSame(answers, prepared.answers());
        assertEquals(AgentExecutionType.RAG, prepared.type());
        assertEquals(List.of("Java"), prepared.scopeTags());
        assertEquals("request-key", prepared.settings().getApiKey());
        assertEquals("输出协议", prepared.settings().getSystemPrompt());
        assertTrue(prepared.history().isEmpty());
        assertFalse(prepared.toString().contains("request-key"));
    }

    @Test
    void documentAssemblyPreservesFullPromptAndHistoryWithoutRagScope() {
        KnowledgeAnswerService answers = mock(KnowledgeAnswerService.class);
        List<ModelMessage> history = new ArrayList<>(List.of(ModelMessage.builder().role("assistant").content("上一题").build()));
        var prepared = (PreparedAgent.Knowledge) service(answers).assemble(ArmoryRequest.builder()
                .type(AgentExecutionType.DOCUMENT).userId(7L).modelSettings(ModelConfig.builder().model("doc").build())
                .documentPrompt("完整文档与面试要求").documentHistory(history).build());
        history.clear();
        verifyNoInteractions(answers);
        assertEquals(AgentExecutionType.DOCUMENT, prepared.type());
        assertNull(prepared.scopeTags());
        assertEquals("完整文档与面试要求", prepared.documentPrompt());
        assertEquals("上一题", prepared.history().get(0).getContent());
    }

    @Test
    void runnerResolvesPluginByRegistrationNameAndRejectsUnknownNames() {
        AgentPlugin plugin = () -> "internal-plugin-name";
        ModelPort model = mock(ModelPort.class);
        var armory = new AgentArmoryService(new DefaultArmoryFactory(null, Map.of("loggingBean", plugin)));
        var prepared = (PreparedAgent.Chat) armory.assemble(chat(model).pluginNames(List.of("loggingBean")).build());
        try (var agent = prepared.agent()) { assertEquals(List.of(plugin), prepared.plugins()); }
        assertThrows(IllegalArgumentException.class, () -> armory.assemble(chat(model).pluginNames(List.of("unknown")).build()));
        assertThrows(IllegalArgumentException.class, () -> armory.assemble(chat(model).pluginNames(List.of("loggingBean", "loggingBean")).build()));
        verifyNoInteractions(model);
    }

    @Test
    void runnerFailureClosesTheAlreadyConstructedAgent() throws Exception {
        DefaultArmoryFactory original = new DefaultArmoryFactory(null, Map.of());
        List<ArmoryNode> nodes = new ArrayList<>(original.nodes());
        AtomicReference<ReactLoopAgent> constructed = new AtomicReference<>();
        ArmoryNode builder = nodes.get(5);
        nodes.set(5, (request, context) -> {
            builder.apply(request, context);
            constructed.set(context.getAgent());
        });
        DefaultArmoryFactory observed = mock(DefaultArmoryFactory.class);
        when(observed.nodes()).thenReturn(nodes);
        ModelPort model = mock(ModelPort.class);
        assertThrows(IllegalArgumentException.class, () -> new AgentArmoryService(observed)
                .assemble(chat(model).pluginNames(List.of("missing")).build()));
        ExecutionException closed = assertThrows(ExecutionException.class,
                () -> constructed.get().send("不能运行").get(5, TimeUnit.SECONDS));
        assertTrue(closed.getCause().getMessage().contains("关闭"));
        verifyNoInteractions(model);
    }

    @Test
    void cancelledOrMixedCapabilityRequestsDoNotStartWork() {
        ModelPort model = mock(ModelPort.class);
        KnowledgeAnswerService answers = mock(KnowledgeAnswerService.class);
        var armory = service(answers);
        KnowledgeCancellation cancellation = new KnowledgeCancellation();
        cancellation.cancel();
        assertThrows(CancellationException.class, () -> armory.assemble(chat(model).cancellation(cancellation).build()));
        assertThrows(IllegalArgumentException.class, () -> armory.assemble(ArmoryRequest.builder()
                .type(AgentExecutionType.RAG).userId(7L).modelSettings(ModelConfig.builder().build()).searchEnabled(true).build()));
        assertThrows(IllegalArgumentException.class, () -> armory.assemble(chat(model).memoryTool(mock(Tool.class)).build()));
        Tool ragTool = mock(Tool.class);
        when(ragTool.name()).thenReturn("rag_search");
        assertThrows(IllegalArgumentException.class, () -> armory.assemble(
                chat(model).searchEnabled(true).webSearchPort(mock(WebSearchPort.class)).ragTool(ragTool).build()),
                "私人知识库工具与公网搜索工具不能混装");
        verifyNoInteractions(model, answers);
    }

    @Test
    void sharedNodeChainKeepsConcurrentRequestsIsolated() throws Exception {
        ModelPort model = mock(ModelPort.class);
        List<ModelConfig> calls = new CopyOnWriteArrayList<>();
        List<List<ModelMessage>> messages = new CopyOnWriteArrayList<>();
        script(model, calls, messages);
        AgentArmoryService armory = service(null);
        List<PreparedAgent.Chat> prepared = IntStream.range(0, 8).parallel().mapToObj(index ->
                (PreparedAgent.Chat) armory.assemble(chat(model).userId((long) index + 1)
                        .modelSettings(ModelConfig.builder().model("model-" + index).apiKey("key-" + index).build())
                        .summary("summary-" + index).build())).toList();
        assertEquals(8, prepared.stream().map(PreparedAgent.Chat::agent).distinct().count());
        verifyNoInteractions(model);
        try {
            List<CompletableFuture<String>> results = IntStream.range(0, 8)
                    .mapToObj(index -> prepared.get(index).agent().send("question-" + index)).toList();
            for (var result : results) assertEquals("回答", result.get(5, TimeUnit.SECONDS));
            assertEquals(8, calls.size());
            for (ModelConfig call : calls) {
                String suffix = call.getModel().substring("model-".length());
                assertEquals("key-" + suffix, call.getApiKey());
                assertTrue(call.getSystemPrompt().contains("summary-" + suffix));
            }
        } finally { prepared.forEach(plan -> plan.agent().close()); }
    }

    private static AgentArmoryService service(KnowledgeAnswerService answers) {
        return new AgentArmoryService(new DefaultArmoryFactory(answers, Map.of()));
    }
    private static ArmoryRequest.ArmoryRequestBuilder chat(ModelPort model) {
        return ArmoryRequest.builder().type(AgentExecutionType.REACT).userId(7L)
                .modelSettings(ModelConfig.builder().model("test").build()).modelPort(model);
    }
    private static void script(ModelPort model, List<ModelConfig> calls, List<List<ModelMessage>> inputs) {
        when(model.stream(any(), anyList())).thenAnswer(invocation -> {
            calls.add(invocation.getArgument(0));
            inputs.add(invocation.getArgument(1));
            return (Flow.Publisher<ModelChunk>) subscriber -> subscriber.onSubscribe(new Flow.Subscription() {
                public void request(long n) {
                    subscriber.onNext(ModelChunk.builder().content("回答").build());
                    subscriber.onComplete();
                }
                public void cancel() {}
            });
        });
    }
}
