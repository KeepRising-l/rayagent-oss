package cn.ray.domain.agent.service.tool;

import cn.ray.application.agent.context.ConversationContextService;
import cn.ray.application.agent.lifecycle.FinalizeNode;
import cn.ray.application.agent.memory.MemoryService;
import cn.ray.application.agent.model.ChatCommand;
import cn.ray.application.agent.model.ChatEvent;
import cn.ray.application.agent.port.ChatOutput;
import cn.ray.application.agent.route.ChatIntentRouter;
import cn.ray.application.agent.service.AgentChatService;
import cn.ray.application.agent.service.ChatApplicationService;
import cn.ray.application.identity.service.AuthService;
import cn.ray.application.kb.model.DocumentChunkEntity;
import cn.ray.application.kb.model.DocumentEntity;
import cn.ray.application.kb.port.DocumentChunkRepository;
import cn.ray.application.kb.port.DocumentRepository;
import cn.ray.application.kb.service.answer.KbChatService;
import cn.ray.application.kb.service.rag.AgenticRagPolicy;
import cn.ray.application.kb.service.rag.ChunkReranker;
import cn.ray.application.session.model.MessageEntity;
import cn.ray.application.session.model.SessionEntity;
import cn.ray.application.session.service.SessionService;
import cn.ray.application.tag.TagService;
import cn.ray.application.usage.service.UsageCollector;
import cn.ray.domain.agent.adapter.port.ModelPort;
import cn.ray.domain.agent.adapter.port.WebFetchPort;
import cn.ray.domain.agent.adapter.port.WebSearchPort;
import cn.ray.domain.agent.model.entity.ArmoryRequest;
import cn.ray.domain.agent.model.entity.PreparedAgent;
import cn.ray.domain.agent.model.enums.AgentExecutionType;
import cn.ray.domain.agent.model.message.ChatMessage;
import cn.ray.domain.agent.model.message.ModelChunk;
import cn.ray.domain.agent.model.valobj.ModelConfig;
import cn.ray.domain.agent.model.valobj.ToolContext;
import cn.ray.domain.agent.service.armory.AgentArmoryService;
import cn.ray.domain.agent.service.armory.factory.DefaultArmoryFactory;
import cn.ray.domain.agent.service.execution.ExecutionCancellation;
import cn.ray.domain.agent.service.execution.AgentExecutionService;
import cn.ray.domain.agent.service.execution.dispatcher.ExecutionDispatcher;
import cn.ray.domain.agent.service.execution.node.ExecutionLifecycleNode;
import cn.ray.domain.agent.service.execution.node.ReactExecutionNode;
import cn.ray.domain.agent.service.execution.node.knowledge.KnowledgeExecutionNode;
import cn.ray.domain.knowledge.adapter.port.DocumentReadPort;
import cn.ray.domain.knowledge.adapter.port.KnowledgeSearchPort;
import cn.ray.domain.knowledge.model.valobj.KnowledgeChunk;
import cn.ray.domain.knowledge.service.answer.KnowledgeAnswerService;
import cn.ray.domain.knowledge.service.rag.CitationAssembler;
import cn.ray.domain.knowledge.service.rag.HybridRetriever;
import cn.ray.runtime.infrastructure.adapter.port.document.DocumentReadAdapter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AgenticRagAndNeighborToolTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void policyRoutesContrastAndMultiTopicQuestionsToAgenticRagWhileKeepingSimpleQuestionsSingleHop() {
        assertTrue(AgenticRagPolicy.shouldUseAgenticRag("对比一下我笔记里的 Spring 事务传播机制和 MySQL 锁机制"));
        assertTrue(AgenticRagPolicy.shouldUseAgenticRag("Redis 与 Memcached 在持久化和淘汰策略上的区别是什么"));
        assertTrue(AgenticRagPolicy.shouldUseAgenticRag("请结合分布式锁和幂等性两篇笔记说明架构方案"));

        assertFalse(AgenticRagPolicy.shouldUseAgenticRag("Spring 事务传播机制有哪些"));
        assertFalse(AgenticRagPolicy.shouldUseAgenticRag("什么是 AQS"));
        assertFalse(AgenticRagPolicy.shouldUseAgenticRag("对比"));
    }

    @Test
    void documentReadAdapterNeighborsEnforcesTenantStatusAndScopeTags() {
        DocumentRepository<DocumentEntity> docRepo = mock(DocumentRepository.class);
        DocumentChunkRepository<DocumentChunkEntity> chunkRepo = mock(DocumentChunkRepository.class);
        DocumentReadAdapter adapter = new DocumentReadAdapter(docRepo, chunkRepo);

        DocumentEntity readyDoc = DocumentEntity.builder()
                .id(10L).userId(7L).title("Spring 笔记").tag("Java").status("READY").isDeleted(false).build();
        when(docRepo.findById(10L)).thenReturn(Optional.of(readyDoc));
        when(chunkRepo.findByDocumentIdAndChunkIndexBetween(10L, 7L, 3, 7)).thenReturn(List.of(
                DocumentChunkEntity.builder().id(105L).documentId(10L).userId(7L).chunkIndex(5).content("块5").chunkType("section").build(),
                DocumentChunkEntity.builder().id(103L).documentId(10L).userId(7L).chunkIndex(3).content("块3").chunkType("section").build()
        ));

        // 窗口超出 2 时自动钳制为 2（center=5 -> [3, 7]）且返回按 chunkIndex 升序
        List<DocumentReadPort.ChunkNeighbor> list = adapter.readNeighbors(10L, 7L, 5, 5, List.of("Java"));
        assertEquals(List.of(3, 5), list.stream().map(DocumentReadPort.ChunkNeighbor::chunkIndex).toList());

        // 跨用户拒答
        assertThrows(IllegalArgumentException.class, () -> adapter.readNeighbors(10L, 999L, 5, 1, null));
        // 跨作用域标签拒答
        assertThrows(IllegalArgumentException.class, () -> adapter.readNeighbors(10L, 7L, 5, 1, List.of("Python")));

        // 未就绪文档拒答
        DocumentEntity parsingDoc = DocumentEntity.builder()
                .id(11L).userId(7L).title("处理中").tag("Java").status("PARSING").isDeleted(false).build();
        when(docRepo.findById(11L)).thenReturn(Optional.of(parsingDoc));
        assertThrows(IllegalStateException.class, () -> adapter.readNeighbors(11L, 7L, 0, 1, null));
    }

    @Test
    void ragSearchAndKbNeighborToolsValidateContextBudgetAndArmoryBoundaries() throws Exception {
        KnowledgeChunk bigChunk = KnowledgeChunk.builder()
                .chunkId(1L).documentId(20L).documentTitle("超长笔记").chunkIndex(4).chunkType("paragraph")
                .content("字".repeat(2000)).similarity(0.92).build();
        KnowledgeSearchPort port = (q, topK, minScore, uid, scopes) -> List.of(bigChunk);
        RagSearchTool ragTool = new RagSearchTool(port, 0.4);

        String ragJson = ragTool.execute("{\"query\":\"test\"}", ToolContext.builder().userId(7L).build());
        JsonNode ragNode = JSON.readTree(ragJson);
        assertEquals(4, ragNode.path("results").get(0).path("chunkIndex").asInt());
        assertTrue(ragNode.path("truncated").asBoolean());

        DocumentReadPort readPort = mock(DocumentReadPort.class);
        when(readPort.readNeighbors(20L, 7L, 4, 1, List.of("Backend"))).thenReturn(List.of(
                new DocumentReadPort.ChunkNeighbor(2L, 20L, "超长笔记", 5, "后续邻近段落", "paragraph")
        ));
        KbReadNeighborTool neighborTool = new KbReadNeighborTool(readPort, List.of("Backend"), ragTool);

        // 缺少 userId 上下文直接拦截
        JsonNode noCtx = JSON.readTree(neighborTool.execute("{\"documentId\":20,\"chunkIndex\":4}", null));
        assertTrue(noCtx.has("error"));

        JsonNode okNeighbor = JSON.readTree(neighborTool.execute(
                "{\"documentId\":20,\"chunkIndex\":4,\"window\":1}", ToolContext.builder().userId(7L).build()));
        assertEquals(1, okNeighbor.path("total").asInt());
        assertEquals(2, ragTool.collectedChunks().size(), "主检索 + 邻近精读应一同汇入去重引用池");

        // Armory 边界：rag_search + kb_read_neighbor 允许同装；孤立 neighbor / 混装公网均抛异常
        var armory = new AgentArmoryService(new DefaultArmoryFactory(mock(KnowledgeAnswerService.class), Map.of()));
        var okPrepared = (PreparedAgent.Chat) armory.assemble(ArmoryRequest.builder()
                .type(AgentExecutionType.REACT).userId(7L)
                .modelSettings(ModelConfig.builder().model("test").build())
                .modelPort(mock(ModelPort.class))
                .ragTool(ragTool).neighborTool(neighborTool).scopeTags(List.of("Backend")).build());
        assertNotNull(okPrepared.agent());

        assertThrows(IllegalArgumentException.class, () -> armory.assemble(ArmoryRequest.builder()
                .type(AgentExecutionType.REACT).userId(7L)
                .modelSettings(ModelConfig.builder().model("test").build())
                .modelPort(mock(ModelPort.class))
                .neighborTool(neighborTool).build()));

        assertThrows(IllegalArgumentException.class, () -> armory.assemble(ArmoryRequest.builder()
                .type(AgentExecutionType.REACT).userId(7L)
                .modelSettings(ModelConfig.builder().model("test").build())
                .modelPort(mock(ModelPort.class))
                .ragTool(ragTool).neighborTool(neighborTool)
                .webSearchPort(mock(WebSearchPort.class)).webFetchPort(mock(WebFetchPort.class))
                .searchEnabled(true).build()));
    }

    @Test
    void chatApplicationServiceExecutesMultiHopAgenticRagWithCitationsAndMissGuard() throws Exception {
        KnowledgeChunk springChunk = KnowledgeChunk.builder()
                .chunkId(101L).documentId(1L).documentTitle("Spring 笔记.md").chunkIndex(1).chunkType("section")
                .content("Spring 事务默认传播行为为 REQUIRED。").similarity(0.91).build();
        KnowledgeChunk mysqlChunk = KnowledgeChunk.builder()
                .chunkId(102L).documentId(2L).documentTitle("MySQL 笔记.md").chunkIndex(2).chunkType("section")
                .content("MySQL InnoDB 行锁包含 Record Lock、Gap Lock 与 Next-Key Lock。").similarity(0.89).build();

        KnowledgeSearchPort vectorPort = (q, topK, minScore, uid, scopes) -> {
            if (q.contains("Spring")) return List.of(springChunk);
            if (q.contains("MySQL")) return List.of(mysqlChunk);
            return List.of();
        };
        DocumentReadPort docReadPort = mock(DocumentReadPort.class);
        when(docReadPort.readNeighbors(eq(1L), eq(1L), eq(1), eq(1), argThat(tags -> tags != null && tags.contains("Java"))))
                .thenReturn(List.of(
                        new DocumentReadPort.ChunkNeighbor(103L, 1L, "Spring 笔记.md", 2, "REQUIRES_NEW 会挂起外层事务并新开事务。", "section")
                ));

        ModelPort model = mock(ModelPort.class);
        AtomicInteger step = new AtomicInteger(0);
        when(model.stream(any(), anyList())).thenAnswer(inv -> {
            int cur = step.incrementAndGet();
            return (Flow.Publisher<ModelChunk>) subscriber -> subscriber.onSubscribe(new Flow.Subscription() {
                private boolean sent;
                public void request(long n) {
                    if (sent) return;
                    sent = true;
                    if (cur == 1) {
                        subscriber.onNext(ModelChunk.builder().toolCalls(List.of(
                                ChatMessage.ToolCall.builder().id("c1").name("rag_search")
                                        .arguments("{\"query\":\"Spring 事务传播\",\"topK\":2}").build(),
                                ChatMessage.ToolCall.builder().id("c2").name("rag_search")
                                        .arguments("{\"query\":\"MySQL 锁机制\",\"topK\":2}").build()
                        )).finishReason("tool_calls").build());
                    } else if (cur == 2) {
                        subscriber.onNext(ModelChunk.builder().toolCalls(List.of(
                                ChatMessage.ToolCall.builder().id("c3").name("kb_read_neighbor")
                                        .arguments("{\"documentId\":1,\"chunkIndex\":1,\"window\":1}").build()
                        )).finishReason("tool_calls").build());
                    } else {
                        subscriber.onNext(ModelChunk.builder()
                                .content("Spring 事务默认 REQUIRED/REQUIRES_NEW [1]；MySQL 使用 Next-Key Lock [2]。")
                                .done(true).build());
                    }
                    subscriber.onComplete();
                }
                public void cancel() {}
            });
        });

        try (HybridRetriever retriever = new HybridRetriever(vectorPort, null)) {
            KnowledgeAnswerService fixedAnswers = new KnowledgeAnswerService(
                    retriever, new CitationAssembler(), model, 12, 5, 0.45);
            AgentArmoryService armory = new AgentArmoryService(new DefaultArmoryFactory(fixedAnswers, Map.of()));
            SessionService sessions = mock(SessionService.class);
            when(sessions.getSession(7L, 1L)).thenReturn(Optional.of(
                    SessionEntity.builder().id(7L).userId(1L).scopeTag("ALL").build()));
            when(sessions.listRecentMessages(7L, 16)).thenReturn(List.of());
            when(sessions.saveMessage(eq(7L), eq(1L), anyString(), anyString(), anyString(), nullable(String.class)))
                    .thenAnswer(call -> MessageEntity.builder().id(10L).sessionId(7L).userId(1L)
                            .role(call.getArgument(2)).content(call.getArgument(3)).build());
            when(sessions.saveMessage(eq(7L), eq(1L), anyString(), anyString(), anyString(), nullable(String.class), isNull(), anyString()))
                    .thenAnswer(call -> MessageEntity.builder().id(11L).sessionId(7L).userId(1L)
                            .role(call.getArgument(2)).content(call.getArgument(3)).conversationStateJson(call.getArgument(7)).build());

            AuthService auth = mock(AuthService.class);
            when(auth.getLlmConfigRaw(1L)).thenReturn(new AuthService.LlmConfig("https://api.deepseek.com", "sk-test", "deepseek-chat"));
            TagService tags = mock(TagService.class);
            when(tags.resolveScopeTags(1L, "ALL")).thenReturn(Set.of("Java"));
            ConversationContextService contexts = mock(ConversationContextService.class);
            when(contexts.prepare(eq(1L), eq(7L), anyLong(), anyInt(), any(), any()))
                    .thenReturn(new ConversationContextService.Prepared("", List.of()));

            AgentChatService agents = new AgentChatService(
                    model, mock(WebSearchPort.class), mock(MemoryService.class), contexts, 16384, armory);
            AgentExecutionService executions = new AgentExecutionService(
                    new ExecutionDispatcher(new ReactExecutionNode(), new KnowledgeExecutionNode()),
                    new ExecutionLifecycleNode(),
                    new cn.ray.domain.agent.service.execution.ExecutionLimits(10, 6, java.time.Duration.ofSeconds(30)));
            KbChatService kbChatService = new KbChatService(armory, "deepseek-chat", mock(UsageCollector.class), executions);

            ChatApplicationService chatApp = new ChatApplicationService(
                    agents, kbChatService, new ChatIntentRouter(), docReadPort, sessions, tags, auth,
                    executions, new FinalizeNode(sessions, mock(UsageCollector.class)), Runnable::run,
                    null, null, retriever, new ChunkReranker(), true, 12, 0.45);

            List<ChatEvent> events = new CopyOnWriteArrayList<>();
            CountDownLatch done = new CountDownLatch(1);
            chatApp.start(new ChatCommand(1L, "对比一下我笔记里的 Spring 事务传播机制和 MySQL 锁机制", "kb", "7", false),
                    new ChatOutput() {
                        public void onEvent(ChatEvent event) { events.add(event); }
                        public void complete() { done.countDown(); }
                    }, new ExecutionCancellation());

            assertTrue(done.await(5, TimeUnit.SECONDS));
            assertTrue(events.stream().anyMatch(e -> e instanceof ChatEvent.ToolCall call && "rag_search".equals(call.name())));
            assertTrue(events.stream().anyMatch(e -> e instanceof ChatEvent.ToolCall call && "kb_read_neighbor".equals(call.name())));
            var citationEvent = events.stream().filter(e -> e instanceof ChatEvent.Citations)
                    .map(e -> (ChatEvent.Citations) e).findFirst();
            assertTrue(citationEvent.isPresent(), "多跳检索与精读完成后应下发合并去重后的 Citations");
            assertEquals(2, citationEvent.get().values().size(), "同文档相邻分块应合并为 2 篇文档引用");
            assertTrue(citationEvent.get().values().stream()
                    .anyMatch(c -> c.content() != null && c.content().contains("REQUIRES_NEW")),
                    "邻近精读内容应并入对应文档引用卡片");
            assertTrue(events.stream().anyMatch(e -> e instanceof ChatEvent.Done));
            assertFalse(events.stream().anyMatch(e -> e instanceof ChatEvent.Miss));

            // 拒答/0命中分支：不得发废引用，应发 Miss
            step.set(0);
            KnowledgeSearchPort emptyVector = (q, topK, minScore, uid, scopes) -> List.of();
            try (HybridRetriever emptyRetriever = new HybridRetriever(emptyVector, null)) {
                ModelPort missModel = mock(ModelPort.class);
                AtomicInteger missStep = new AtomicInteger(0);
                when(missModel.stream(any(), anyList())).thenAnswer(inv -> {
                    int s = missStep.incrementAndGet();
                    return (Flow.Publisher<ModelChunk>) subscriber -> subscriber.onSubscribe(new Flow.Subscription() {
                        private boolean sent;
                        public void request(long n) {
                            if (sent) return;
                            sent = true;
                            if (s == 1) {
                                subscriber.onNext(ModelChunk.builder().toolCalls(List.of(
                                        ChatMessage.ToolCall.builder().id("m1").name("rag_search")
                                                .arguments("{\"query\":\"不存在的主题\",\"topK\":2}").build()
                                )).finishReason("tool_calls").build());
                            } else {
                                subscriber.onNext(ModelChunk.builder().content("知识库中没有相关内容。").done(true).build());
                            }
                            subscriber.onComplete();
                        }
                        public void cancel() {}
                    });
                });
                AgentChatService missAgents = new AgentChatService(
                        missModel, mock(WebSearchPort.class), mock(MemoryService.class), contexts, 16384, armory);
                ChatApplicationService missChatApp = new ChatApplicationService(
                        missAgents, kbChatService, new ChatIntentRouter(), docReadPort, sessions, tags, auth,
                        executions, new FinalizeNode(sessions, mock(UsageCollector.class)), Runnable::run,
                        null, null, emptyRetriever, new ChunkReranker(), true, 12, 0.45);
                List<ChatEvent> missEvents = new CopyOnWriteArrayList<>();
                CountDownLatch missDone = new CountDownLatch(1);
                missChatApp.start(new ChatCommand(1L, "对比不存在的知识A和知识B的区别", "kb", "7", false),
                        new ChatOutput() {
                            public void onEvent(ChatEvent event) { missEvents.add(event); }
                            public void complete() { missDone.countDown(); }
                        }, new ExecutionCancellation());
                assertTrue(missDone.await(5, TimeUnit.SECONDS));
                assertTrue(missEvents.stream().anyMatch(e -> e instanceof ChatEvent.Miss), "0命中/拒答时应触发 Miss 事件");
                assertFalse(missEvents.stream().anyMatch(e -> e instanceof ChatEvent.Citations), "拒答时不得下发废引用");
            }
        }
    }
}
