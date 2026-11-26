package cn.ray.application.agent.service;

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
import cn.ray.domain.agent.model.valobj.ToolSchema;
import cn.ray.domain.agent.service.execution.CancellationSignal;

import cn.ray.application.kb.port.EmbeddingPort;
import cn.ray.application.agent.model.LlmOverride;
import cn.ray.domain.agent.service.react.ReactLoopAgent;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AgentChatServiceTest {
    private final ScriptedModel model = new ScriptedModel();
    private final EmbeddingPort embedding = mock(EmbeddingPort.class);
    private final MemoryService memories = new MemoryService(new TestMemoryRepository(), embedding);
    private final ConversationContextService contexts = mock(ConversationContextService.class);
    private final AgentChatService service = new AgentChatService(model, mock(WebSearchPort.class), memories, contexts,
            16384, new AgentArmoryService(new DefaultArmoryFactory(null, Map.of())));
    private final LlmOverride llm = new LlmOverride("https://example.test", "test", "test");

    AgentChatServiceTest() {
        when(contexts.prepare(anyLong(), anyLong(), anyLong(), anyInt(), any(), any()))
                .thenReturn(new ConversationContextService.Prepared("", List.of()));
        when(contexts.prepare(anyLong(), anyLong(), anyLong(), anyInt(), any(), any(), eq(false)))
                .thenReturn(new ConversationContextService.Prepared("", List.of()));
    }

    @Test void quickIntroductionUsesPersonaAndOnlyOwnMemoriesWithoutEmbedding() throws Exception {
        memories.save(1, "正在准备 Java 面试", 7L);
        memories.save(2, "正在学习 Python", 8L);
        clearInvocations(embedding);
        model.enqueue(ModelChunk.builder().content("我是RayAgent，是由一位不愿意透露姓名的同学赋予了我生命！").build());

        var prepared = service.prepare(1, 7, 99, "你是谁", ChatIntentRouter.Route.DIRECT,
                llm, CancellationSignal.none(), true);
        try (var agent = prepared.agent()) { agent.send("你是谁").get(5, TimeUnit.SECONDS); }

        ModelConfig config = model.configs.get(0);
        assertTrue(config.isFastReply());
        assertTrue(config.getSystemPrompt().contains("我是RayAgent，是由一位不愿意透露姓名的同学赋予了我生命！"));
        assertTrue(config.getSystemPrompt().contains("正在准备 Java 面试"));
        assertFalse(config.getSystemPrompt().contains("正在学习 Python"));
        assertTrue(config.getTools().isEmpty());
        verifyNoInteractions(embedding);
        verify(contexts).prepare(anyLong(), anyLong(), anyLong(), anyInt(), any(), any(), eq(false));
    }

    @Test void configuredAssistantNameReachesActualModelSystemPrompt() throws Exception {
        var profiles = mock(cn.ray.application.assistant.AssistantProfileService.class);
        when(profiles.get(1)).thenReturn(new cn.ray.application.assistant.AssistantProfile("小满", null));
        var configured = new AgentChatService(model, mock(WebSearchPort.class), memories, contexts,
                16384, new AgentArmoryService(new DefaultArmoryFactory(null, Map.of())), profiles);
        model.enqueue(ModelChunk.builder().content("我是小满").build());
        var prepared = configured.prepare(1, 7, 99, "你叫什么", ChatIntentRouter.Route.DIRECT, llm, CancellationSignal.none(), true);
        try (var agent = prepared.agent()) { agent.send("你叫什么").get(5, TimeUnit.SECONDS); }
        assertTrue(model.configs.get(0).getSystemPrompt().contains("我是小满，是由"));
        assertFalse(model.configs.get(0).getSystemPrompt().contains("你是 RayAgent"));
    }

    @Test void quickOrdinaryAnswersAvoidEmbeddingAndToolsKeepDefaultThinking() throws Exception {
        memories.save(1, "喜欢 Java 例子", 7L);
        clearInvocations(embedding);
        model.enqueue(ModelChunk.builder().content("2").build());
        var direct = service.prepare(1, 7, 99, "1+1", ChatIntentRouter.Route.DIRECT, llm, CancellationSignal.none(), true);
        try (var agent = direct.agent()) { agent.send("1+1").get(5, TimeUnit.SECONDS); }
        assertTrue(model.configs.get(0).isFastReply());
        verifyNoInteractions(embedding);

        model.enqueue(ModelChunk.builder().content("工具回答").build());
        var tools = service.prepare(1, 7, 99, "今天的天气", ChatIntentRouter.Route.AGENT, llm, CancellationSignal.none(), true);
        try (var agent = tools.agent()) { agent.send("今天的天气").get(5, TimeUnit.SECONDS); }
        assertFalse(model.configs.get(1).isFastReply());
        assertFalse(model.configs.get(1).getTools().isEmpty());
    }

    @Test void directChatRestoresHistoryAndSummaryAndDoesNotAdvertiseWebTools() throws Exception {
        when(contexts.prepare(anyLong(), anyLong(), anyLong(), anyInt(), any(), any()))
                .thenReturn(new ConversationContextService.Prepared("用户在学习Java",
                        List.of(ChatMessage.builder().role("user").content("我想学习泛型").build())));
        model.enqueue(ModelChunk.builder().content("回答").build());
        var prepared = prepare(1, 7, "继续解释", ChatIntentRouter.Route.DIRECT);
        try (ReactLoopAgent agent = prepared.agent()) {
            assertEquals("回答", agent.send("继续解释").get(5, TimeUnit.SECONDS));
        }
        assertEquals(List.of("我想学习泛型", "继续解释"), model.messages.get(0).stream().map(ModelMessage::getContent).toList());
        assertTrue(model.configs.get(0).getSystemPrompt().contains("用户在学习Java"));
        assertTrue(model.configs.get(0).getTools().isEmpty());
        assertFalse(model.configs.get(0).isFastReply());
        assertTrue(memories.list(1).isEmpty());
    }

    @Test void autoCrawlerRequestActuallyReceivesSearchToolAndHonestToolInstructions() throws Exception {
        String question = "帮我写一个爬取豆瓣电影的脚本";
        var decision = new ChatIntentRouter().route("auto", question, llm, CancellationSignal.none());
        model.enqueue(ModelChunk.builder().content("先核对公开资料，再给实现方案").build());
        var prepared = service.prepare(1, 7, 99, question, decision.route(), llm, CancellationSignal.none(), true);
        try (var agent = prepared.agent()) { agent.send(question).get(5, TimeUnit.SECONDS); }
        var config = model.configs.get(0);
        assertTrue(config.getTools().stream().anyMatch(tool -> "web_search".equals(tool.getName())));
        assertTrue(config.isFastReply());
        assertTrue(config.getSystemPrompt().contains("根据完整问题和上下文判断"));
        assertTrue(config.getSystemPrompt().contains("不能声称已经执行"));
    }

    @Test void explicitOfflineRequestCannotExecuteAnInventedWebSearchCall() throws Exception {
        WebSearchPort search = mock(WebSearchPort.class);
        var offline = new AgentChatService(model, search, memories, contexts, 16384,
                new AgentArmoryService(new DefaultArmoryFactory(null, Map.of())));
        String question = "不要联网，解释 Java 泛型";
        var decision = new ChatIntentRouter().route("agent", question, llm, CancellationSignal.none());
        // 即使上游模型返回了不在本轮 schema 中的工具调用，执行器也不能实际访问搜索端口。
        model.enqueue(ModelChunk.builder().toolCalls(List.of(ChatMessage.ToolCall.builder()
                .id("forbidden-search").name("web_search").arguments("{\"query\":\"Java generics\"}").build())).build());
        model.enqueue(ModelChunk.builder().content("根据已有知识解释泛型").build());

        var prepared = offline.prepare(1, 7, 99, question, decision.route(), llm, CancellationSignal.none(), true);
        try (var agent = prepared.agent()) {
            assertEquals("根据已有知识解释泛型", agent.send(question).get(5, TimeUnit.SECONDS));
        }

        verifyNoInteractions(search);
        assertTrue(model.configs.stream().allMatch(config -> config.getTools().isEmpty()));
        var rejected = model.messages.get(1).stream().filter(item -> "tool".equals(item.getRole())).findFirst().orElseThrow();
        assertEquals("forbidden-search", rejected.getToolCallId());
        assertTrue(rejected.getContent().contains("不存在"));
    }

    @Test void explicitToolWriteSurvivesNewAgentInstancesAndIsIsolatedPerUser() throws Exception {
        String request = "请记住，我喜欢 Java 示例";
        model.enqueue(ModelChunk.builder().toolCalls(List.of(ChatMessage.ToolCall.builder()
                .id("memory1").name("memory_save").arguments("{\"content\":\"我喜欢 Java 示例\"}").build())).build());
        model.enqueue(ModelChunk.builder().content("已记住").build());
        var writing = prepare(1, 7, request, ChatIntentRouter.Route.AGENT);
        try (ReactLoopAgent agent = writing.agent()) {
            assertTrue(writing.checkedResponse(agent.send(request).get(5, TimeUnit.SECONDS)).contains("已保存记忆"));
        }
        assertEquals(List.of("memory_save"), model.configs.get(0).getTools().stream().map(ToolSchema::getName).toList());
        assertEquals(1, memories.list(1).size());

        model.enqueue(ModelChunk.builder().content("Java示例").build());
        var newSession = prepare(1, 8, "讲一下循环", ChatIntentRouter.Route.DIRECT);
        try (ReactLoopAgent agent = newSession.agent()) { agent.send("讲一下循环").get(5, TimeUnit.SECONDS); }
        assertTrue(model.configs.get(2).getSystemPrompt().contains("我喜欢 Java 示例"));

        model.enqueue(ModelChunk.builder().content("普通回答").build());
        var otherUser = prepare(2, 9, "讲一下循环", ChatIntentRouter.Route.DIRECT);
        try (ReactLoopAgent agent = otherUser.agent()) { agent.send("讲一下循环").get(5, TimeUnit.SECONDS); }
        assertFalse(model.configs.get(3).getSystemPrompt().contains("我喜欢 Java 示例"));
    }

    @Test void autoCurrentAgeQuestionCallsSearchEvenAfterAnEarlierOfflineAnswer() throws Exception {
        String question = "nba现在年龄最大的十名球星是谁";
        WebSearchPort search = mock(WebSearchPort.class);
        when(search.search(anyString(), anyInt())).thenReturn(List.of(new WebSearchPort.WebSearchHit(
                "现役球员资料", "https://example.test/players", "当前名单和出生日期", 0.9)));
        when(contexts.prepare(anyLong(), anyLong(), anyLong(), anyInt(), any(), any(), eq(false)))
                .thenReturn(new ConversationContextService.Prepared("", List.of(
                        ChatMessage.builder().role("user").content("写一个爱心动画").build(),
                        ChatMessage.builder().role("assistant").content("这次没有联网工具").build())));
        var searchable = new AgentChatService(model, search, memories, contexts, 16384,
                new AgentArmoryService(new DefaultArmoryFactory(null, Map.of())));
        var decision = new ChatIntentRouter().route("auto", question, llm, CancellationSignal.none(),
                List.of("写一个爱心动画"));
        model.enqueue(ModelChunk.builder().toolCalls(List.of(ChatMessage.ToolCall.builder()
                .id("search-age").name("web_search").arguments("{\"query\":\"oldest active NBA players\",\"max_results\":5}").build())).build());
        model.enqueue(ModelChunk.builder().content("已根据当前球员资料核对名单").build());
        var prepared = searchable.prepare(1, 7, 99, question, decision.route(), llm, CancellationSignal.none(), true);
        try (var agent = prepared.agent()) {
            assertEquals("已根据当前球员资料核对名单", agent.send(question).get(5, TimeUnit.SECONDS));
        }
        verify(search).search("oldest active NBA players", 5);
        assertEquals(2, model.configs.size());
        assertEquals(List.of("web_search"), model.configs.get(0).getTools().stream().map(ToolSchema::getName).toList());
        assertTrue(model.configs.get(0).isFastReply());
        assertTrue(model.configs.get(0).getSystemPrompt().contains("以本轮工具列表为准"));
        var toolResult = model.messages.get(1).stream().filter(item -> "tool".equals(item.getRole())).findFirst().orElseThrow();
        assertEquals("search-age", toolResult.getToolCallId());
        assertTrue(toolResult.getContent().contains("https://example.test/players"));
        assertTrue(prepared.checkedResponse("回答").contains("https://example.test/players"));
    }

    @Test void modelCannotClaimMemoryWasSavedWithoutExecutingTheTool() throws Exception {
        model.enqueue(ModelChunk.builder().content("我已经记住了").build());
        var prepared = prepare(1, 7, "请记住，我喜欢 Java", ChatIntentRouter.Route.AGENT);
        try (ReactLoopAgent agent = prepared.agent()) {
            String generated = agent.send("请记住，我喜欢 Java").get(5, TimeUnit.SECONDS);
            assertTrue(prepared.checkedResponse(generated).contains("没有成功保存"));
        }
        assertTrue(memories.list(1).isEmpty());
    }

    @Test void searchReferencesKeepTheAnswerAndUrlsWithoutAppendingRawExcerpts() {
        var prepared = new AgentChatService.Prepared(null, null, null, List.of(
                new WebSearchPort.WebSearchHit("有效来源", "https://example.test/players", "不应附加的长篇原文摘要", 0.9),
                new WebSearchPort.WebSearchHit("重复来源", "https://example.test/players", "重复摘录", 0.8),
                new WebSearchPort.WebSearchHit("非法来源", "javascript:alert(1)", "危险摘录", 0.7)));
        String table = "| 球员 | 年龄 |\n| --- | --- |\n| 示例 | 41 |";
        String answer = prepared.checkedResponse(table);
        assertTrue(answer.startsWith(table));
        var sources = cn.ray.application.content.MessageContent.blocks(answer);
        assertEquals(1, sources.size());
        assertEquals("web_search", sources.get(0).block().path("source").asText());
        assertEquals("https://example.test/players", sources.get(0).block().path("url").asText());
        assertFalse(sources.get(0).block().has("description"));
        assertFalse(answer.contains("长篇原文摘要"));
        assertFalse(answer.contains("javascript:"));
        assertEquals(table, new AgentChatService.Prepared(null, null, null, List.of()).checkedResponse(table));
    }

    @Test void automaticArithmeticCanAnswerInOneCallWithoutExecutingSearchOrEmbedding() throws Exception {
        WebSearchPort search = mock(WebSearchPort.class);
        var automatic = new AgentChatService(model, search, memories, contexts, 16384,
                new AgentArmoryService(new DefaultArmoryFactory(null, Map.of())));
        model.enqueue(ModelChunk.builder().content("2").build());
        var route = new ChatIntentRouter().route("auto", "1+1", llm, CancellationSignal.none()).route();
        var prepared = automatic.prepare(1, 7, 99, "1+1", route, llm, CancellationSignal.none(), true);
        try (var agent = prepared.agent()) { assertEquals("2", agent.send("1+1").get(5, TimeUnit.SECONDS)); }
        assertEquals(1, model.configs.size());
        assertEquals(List.of("web_search"), model.configs.get(0).getTools().stream().map(ToolSchema::getName).toList());
        assertTrue(model.configs.get(0).isFastReply());
        verifyNoInteractions(search, embedding);
        verify(contexts).prepare(anyLong(), anyLong(), anyLong(), anyInt(), any(), any(), eq(false));
    }

    private AgentChatService.Prepared prepare(long userId, long sessionId, String question, ChatIntentRouter.Route route) {
        return service.prepare(userId, sessionId, 99, question, route, llm, CancellationSignal.none());
    }

    private static final class ScriptedModel implements ModelPort {
        final Queue<ModelChunk[]> scripts = new ArrayDeque<>();
        final List<ModelConfig> configs = new ArrayList<>();
        final List<List<ModelMessage>> messages = new ArrayList<>();
        void enqueue(ModelChunk... chunks) { scripts.add(chunks); }
        @Override public Flow.Publisher<ModelChunk> stream(ModelConfig config, List<ModelMessage> input) {
            configs.add(config);
            messages.add(List.copyOf(input));
            ModelChunk[] script = scripts.remove();
            return subscriber -> subscriber.onSubscribe(new Flow.Subscription() {
                @Override public void request(long n) {
                    for (ModelChunk chunk : script) subscriber.onNext(chunk);
                    subscriber.onComplete();
                }
                @Override public void cancel() {}
            });
        }
        @Override public String generate(ModelConfig config, List<ModelMessage> input) { throw new UnsupportedOperationException(); }
    }
}
