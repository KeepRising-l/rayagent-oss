package cn.ray.application.agent.service;

import cn.ray.application.agent.context.ContextSummaryRepository;
import cn.ray.application.agent.context.ConversationContextService;
import cn.ray.application.agent.memory.MemoryService;
import cn.ray.application.agent.route.ChatIntentRouter;
import cn.ray.runtime.support.TestMemoryRepository;

import cn.ray.domain.agent.adapter.port.ModelPort;
import cn.ray.domain.agent.service.armory.AgentArmoryService;
import cn.ray.domain.agent.service.armory.factory.DefaultArmoryFactory;
import cn.ray.domain.agent.adapter.port.WebSearchPort;
import cn.ray.domain.agent.model.message.ChatMessage;
import cn.ray.domain.agent.model.message.ModelChunk;
import cn.ray.domain.agent.model.message.ModelMessage;
import cn.ray.domain.agent.model.valobj.ModelConfig;
import cn.ray.domain.knowledge.adapter.port.DocumentReadPort;

import cn.ray.application.session.model.MessageEntity;
import cn.ray.application.session.model.SessionEntity;
import cn.ray.application.kb.port.EmbeddingPort;
import cn.ray.application.kb.service.answer.KbChatService;
import cn.ray.application.identity.service.AuthService;
import cn.ray.application.session.service.SessionService;
import cn.ray.application.tag.TagService;
import cn.ray.application.usage.service.UsageCollector;
import cn.ray.runtime.trigger.http.memory.MemoryController;
import cn.ray.runtime.trigger.http.common.GlobalExceptionHandler;
import cn.ray.runtime.trigger.http.chat.ChatController;
import cn.ray.runtime.trigger.http.common.auth.AuthAttributes;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.Flow;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 经过真实路由、上下文装配、Agent、Controller 和 SSE 的协议验证；模型使用脚本替身。 */
class AgentHttpFlowTest {
    private final SessionService sessions = mock(SessionService.class);
    private final KbChatService kb = mock(KbChatService.class);
    private final TagService tags = mock(TagService.class);
    private final AuthService auth = mock(AuthService.class);
    private final ScriptedModel model = new ScriptedModel();
    private final WebSearchPort search = mock(WebSearchPort.class);
    private final MemoryService memories = new MemoryService(new TestMemoryRepository(), mock(EmbeddingPort.class));
    private MockMvc mvc;

    @BeforeEach void setup() {
        when(auth.getLlmConfigRaw(1L)).thenReturn(new AuthService.LlmConfig("https://example.test", "test", "test"));
        when(sessions.getSession(7L, 1L)).thenReturn(Optional.of(SessionEntity.builder()
                .id(7L).userId(1L).mode("AGENT").scopeTag("ALL").build()));
        when(sessions.saveMessage(anyLong(), anyLong(), anyString(), anyString(), anyString(), any()))
                .thenAnswer(call -> MessageEntity.builder().id(99L).sessionId(call.getArgument(0))
                        .userId(call.getArgument(1)).role(call.getArgument(2)).content(call.getArgument(3)).build());
        when(sessions.saveMessage(anyLong(), anyLong(), anyString(), anyString(), anyString(), any(), any(), any()))
                .thenAnswer(call -> MessageEntity.builder().id(99L).sessionId(call.getArgument(0))
                        .userId(call.getArgument(1)).role(call.getArgument(2)).content(call.getArgument(3))
                        .conversationStateJson(call.getArgument(7)).build());
        when(sessions.listMessages(7L)).thenReturn(List.of(
                MessageEntity.builder().id(1L).userId(1L).role("USER").status("DONE").content("我在学泛型").build(),
                MessageEntity.builder().id(99L).userId(1L).role("USER").status("DONE").content("当前消息占位").build()));
        ContextSummaryRepository summaries = mock(ContextSummaryRepository.class);
        when(summaries.find(anyLong(), anyLong())).thenReturn(Optional.empty());
        var service = new AgentChatService(model, search, memories,
                new ConversationContextService(sessions, summaries, model), 16384,
                new AgentArmoryService(new DefaultArmoryFactory(null, Map.of())));
        var controller = new ChatController(cn.ray.runtime.support.ChatTestSupport.chats(service, kb, new ChatIntentRouter(), mock(DocumentReadPort.class),
                sessions, tags, mock(UsageCollector.class), auth));
        mvc = MockMvcBuilders.standaloneSetup(controller, new MemoryController(memories))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @Test void autoRestoresPriorMessagesAndCanAnswerWithoutUsingItsSearchCapability() throws Exception {
        model.classification = "{\"route\":\"DIRECT\"}";
        model.scripts.add(ModelChunk.builder().content("泛型示例").build());
        String events = chat("auto", "继续解释");
        assertTrue(events.contains("\"route\":\"AUTO\""), events);
        assertTrue(events.contains("泛型示例"), events);
        assertTrue(events.contains("\"done\":true"), events);
        assertEquals(List.of("我在学泛型", "继续解释"), model.inputs.get(0).stream().map(ModelMessage::getContent).toList());
        assertEquals(List.of("web_search"), model.configs.get(0).getTools().stream().map(tool -> tool.getName()).toList());
        assertEquals(1, model.inputs.size());
        verifyNoInteractions(search);
        assertEquals(0, model.classificationCalls);
        verify(sessions).saveMessage(eq(7L), eq(1L), eq("ASSISTANT"), eq("泛型示例"), eq("DONE"), isNull(), isNull(), anyString());
    }

    @Test void privateDocumentRouteInvokesExistingKnowledgePipeline() throws Exception {
        when(tags.resolveScopeTags(1L, "ALL")).thenReturn(Set.of("java"));
        when(sessions.listRecentMessages(7L, 10)).thenReturn(List.of());
        var answers = mock(cn.ray.domain.knowledge.service.answer.KnowledgeAnswerService.class);
        when(kb.prepareRag(anyLong(), anySet(), any(), any())).thenReturn(new cn.ray.domain.agent.model.entity.PreparedAgent.Knowledge(
                cn.ray.domain.agent.model.enums.AgentExecutionType.RAG, answers, 1L, Set.of("java"),
                ModelConfig.builder().build(), null, List.of(), List.of()));
        doAnswer(call -> {
            cn.ray.domain.knowledge.service.answer.KnowledgeStreamCallback callback = call.getArgument(5);
            callback.onCitations(List.of(new cn.ray.domain.knowledge.service.rag.CitationAssembler.Citation(
                    1, 3L, 2L, "泛型资料", "资料片段", 0.9)));
            callback.onMiss();
            callback.onDelta("文档答案");
            callback.onComplete();
            return null;
        }).when(answers).answer(anyString(), anyLong(), anyCollection(), any(), any(), any());
        String events = chat("auto", "查找我的文档中的泛型说明");
        assertTrue(events.contains("KNOWLEDGE"), events);
        assertTrue(events.contains("文档答案"), events);
        assertTrue(events.contains("\"citations\""), events);
        assertTrue(events.contains("\"chunkId\":3"), events);
        assertTrue(events.contains("\"miss\":true"), events);
        assertTrue(events.indexOf("\"message\"") < events.indexOf("\"done\":true"), events);
        assertTrue(model.inputs.isEmpty());
    }

    @Test void structuredModelAnswerAndFinalSavedIdTravelThroughRealSse() throws Exception {
        String fixture = java.nio.file.Files.readString(java.nio.file.Path.of("../ray-agent-fronted/scripts/fixtures/content-blocks.json"));
        String content = "前文\n```ray-content\n" + fixture + "\n```\n";
        model.scripts.add(ModelChunk.builder().content(content).build());
        String events = chat("direct", "给我一个交互示例");
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        var snapshots = events.lines().filter(l -> l.startsWith("data:")).map(l -> {
            try { return json.readTree(l.substring(5)); } catch (Exception e) { throw new RuntimeException(e); }
        }).filter(n -> n.has("message")).toList();
        assertEquals(1, snapshots.size());
        assertEquals(99L, snapshots.get(0).path("message").path("id").asLong());
        assertEquals(content, snapshots.get(0).path("message").path("content").asText());
        assertEquals(10, cn.ray.application.content.MessageContent.blocks(content).size());
        assertTrue(model.configs.get(0).getSystemPrompt().contains("ray-content"));
    }

    @Test void linkCardsComeFromActualExecutedSearchToolWithoutInventedImages() throws Exception {
        when(search.search("Java", 5)).thenReturn(List.of(new WebSearchPort.WebSearchHit("Java 官方资料", "https://openjdk.org/", "真实工具摘要", 1)));
        model.scripts.add(ModelChunk.builder().toolCalls(List.of(ChatMessage.ToolCall.builder().id("search1")
                .name("web_search").arguments("{\"query\":\"Java\"}").build())).build());
        model.scripts.add(ModelChunk.builder().content("搜索结论").build());
        String events = chat("agent", "搜索 Java 官方资料");
        verify(search).search("Java", 5);
        assertTrue(events.contains("link_card")); assertTrue(events.contains("https://openjdk.org/"));
        assertFalse(events.contains("真实工具摘要")); assertFalse(events.contains("image_gallery"));
        assertTrue(model.inputs.get(1).stream().anyMatch(message -> "tool".equals(message.getRole())
                && message.getContent().contains("真实工具摘要")));
    }

    @Test void mixedPrivateAndOnlineIntentAsksForScopeWithoutCallingModels() throws Exception {
        String events = chat("auto", "把我的文档和今天网上的消息一起搜索");
        assertTrue(events.contains("CLARIFY"), events);
        assertTrue(events.contains("请先选择"), events);
        assertTrue(model.inputs.isEmpty());
        assertEquals(0, model.classificationCalls);
    }

    @Test void explicitMemoryWriteIsConfirmedByExecutedToolAndCrudIsUserScoped() throws Exception {
        model.scripts.add(ModelChunk.builder().toolCalls(List.of(ChatMessage.ToolCall.builder().id("save1")
                .name("memory_save").arguments("{\"content\":\"我喜欢 Java 示例\"}").build())).build());
        model.scripts.add(ModelChunk.builder().content("模型的保存承诺").build());
        String events = chat("direct", "请记住，我喜欢 Java 示例");
        assertTrue(events.contains("memory_save"), events);
        assertTrue(events.contains("已保存记忆：我喜欢 Java 示例"), events);
        assertFalse(events.contains("模型的保存承诺"), events);
        long id = memories.list(1).get(0).id();
        mvc.perform(get("/api/memory").requestAttr(AuthAttributes.AUTH_USER_ID, 2L))
                .andExpect(jsonPath("$.data").isEmpty());
        mvc.perform(put("/api/memory/{id}", id).requestAttr(AuthAttributes.AUTH_USER_ID, 2L)
                        .contentType("application/json").content("{\"content\":\"篡改\",\"userId\":1}"))
                .andExpect(jsonPath("$.code").value(404));
        mvc.perform(delete("/api/memory/{id}", id).requestAttr(AuthAttributes.AUTH_USER_ID, 2L))
                .andExpect(jsonPath("$.code").value(404));
        mvc.perform(get("/api/memory/MEMORY.md").requestAttr(AuthAttributes.AUTH_USER_ID, 1L))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("我喜欢 Java 示例")));
        mvc.perform(delete("/api/memory/{id}", id).requestAttr(AuthAttributes.AUTH_USER_ID, 1L))
                .andExpect(jsonPath("$.data").value(true));
        assertTrue(memories.list(1).isEmpty());
    }

    private String chat(String mode, String message) throws Exception {
        String body = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(
                Map.of("mode", mode, "message", message, "sessionId", "7", "userId", 2));
        MvcResult started = mvc.perform(post("/api/chat/stream").requestAttr(AuthAttributes.AUTH_USER_ID, 1L)
                .contentType("application/json").content(body)).andExpect(request().asyncStarted()).andReturn();
        started.getAsyncResult(5000);
        return mvc.perform(asyncDispatch(started)).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
    }

    private static class ScriptedModel implements ModelPort {
        String classification;
        int classificationCalls;
        final Queue<ModelChunk> scripts = new ArrayDeque<>();
        final List<ModelConfig> configs = new ArrayList<>();
        final List<List<ModelMessage>> inputs = new ArrayList<>();
        @Override public String generate(ModelConfig config, List<ModelMessage> input) {
            classificationCalls++;
            return classification;
        }
        @Override public Flow.Publisher<ModelChunk> stream(ModelConfig config, List<ModelMessage> input) {
            configs.add(config);
            inputs.add(List.copyOf(input));
            ModelChunk chunk = scripts.remove();
            return subscriber -> subscriber.onSubscribe(new Flow.Subscription() {
                private boolean sent;
                @Override public void request(long n) {
                    if (sent) return;
                    sent = true;
                    subscriber.onNext(chunk);
                    subscriber.onComplete();
                }
                @Override public void cancel() {}
            });
        }
    }
}
