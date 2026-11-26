package cn.ray.runtime.trigger.http.chat;

import cn.ray.application.agent.route.ChatIntentRouter;
import cn.ray.application.agent.context.ConversationState;
import cn.ray.application.agent.service.AgentChatService;
import cn.ray.application.identity.service.AuthService;
import cn.ray.application.kb.service.answer.KbChatService;
import cn.ray.application.session.model.MessageEntity;
import cn.ray.application.session.model.SessionEntity;
import cn.ray.application.session.service.SessionService;
import cn.ray.application.tag.TagService;
import cn.ray.application.usage.service.UsageCollector;
import cn.ray.domain.agent.adapter.port.ModelPort;
import cn.ray.domain.agent.model.message.ModelChunk;
import cn.ray.domain.agent.model.message.ModelMessage;
import cn.ray.domain.agent.model.valobj.ModelConfig;
import cn.ray.domain.agent.service.armory.AgentArmoryService;
import cn.ray.domain.agent.service.armory.factory.DefaultArmoryFactory;
import cn.ray.domain.knowledge.adapter.port.DocumentReadPort;
import cn.ray.domain.knowledge.adapter.port.KnowledgeSearchPort;
import cn.ray.domain.knowledge.model.valobj.KnowledgeChunk;
import cn.ray.domain.knowledge.service.answer.KnowledgeAnswerService;
import cn.ray.domain.knowledge.service.answer.KnowledgeCancellation;
import cn.ray.domain.knowledge.service.answer.KnowledgeStreamCallback;
import cn.ray.domain.knowledge.service.rag.CitationAssembler;
import cn.ray.domain.knowledge.service.rag.HybridRetriever;
import cn.ray.runtime.support.ChatTestSupport;
import cn.ray.runtime.trigger.http.common.auth.AuthAttributes;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 使用真实 HTTP、装配和 RAG 链，检索与模型协议使用可控实现，只检查输入传递与权限。 */
class KbFollowupFlowTest {
    @ParameterizedTest
    @CsvSource({"kb,false", "auto,false", "kb,true", "auto,true"})
    void contextualRetrievalReachesAnswerAndCitationWhileRawPronounMisses(String mode, boolean structured) throws Exception {
        String question = "它的终止条件有哪些";
        String anchor = structured ? "ReactLoopAgent 的执行流程" : "总结我的笔记中 ReactLoopAgent 的执行流程";
        KnowledgeSearchPort search = mock(KnowledgeSearchPort.class);
        when(search.search(anyString(), anyInt(), anyDouble(), eq(1L), eq(List.of("Java"))))
                .thenAnswer(call -> {
                    if (!((String) call.getArgument(0)).contains("ReactLoopAgent")) return List.of();
                    var hits = new java.util.ArrayList<KnowledgeChunk>();
                    if (structured) hits.add(KnowledgeChunk.builder().chunkId(99L).documentId(99L).documentTitle("其他资料")
                            .content("OTHER_DOCUMENT_SENTINEL").similarity(.99).build());
                    hits.add(KnowledgeChunk.builder().chunkId(11L).documentId(2L).documentTitle("Agent 笔记")
                            .content("ReactLoopAgent 达到步数上限则结束。").similarity(0.9).build());
                    return hits;
                });
        ModelPort model = mock(ModelPort.class);
        when(model.stream(any(), anyList())).thenReturn(subscriber -> subscriber.onSubscribe(new Flow.Subscription() {
            private boolean sent;
            public void request(long count) {
                if (sent) return;
                sent = true;
                subscriber.onNext(ModelChunk.builder().content("达到步数上限则结束 [1]").done(true).build());
                subscriber.onComplete();
            }
            public void cancel() {}
        }));

        try (var retriever = new HybridRetriever(search, null)) {
            var answers = new KnowledgeAnswerService(retriever, new CitationAssembler(), model, 12, 5, 0.45);
            AtomicBoolean missed = new AtomicBoolean();
            answers.answer(question, 1L, List.of("Java"), ModelConfig.builder().build(), new KnowledgeCancellation(),
                    new KnowledgeStreamCallback() {
                        public void onDelta(String text) {}
                        public void onCitations(List<CitationAssembler.Citation> values) {}
                        public void onMiss() { missed.set(true); }
                        public void onComplete() {}
                        public void onError(String error) { fail(error); }
                    });
            assertTrue(missed.get(), "对照输入只有代词，检索脚本应明确未命中");
            verifyNoInteractions(model);

            SessionService sessions = mock(SessionService.class);
            when(sessions.getSession(7L, 1L)).thenReturn(Optional.of(SessionEntity.builder()
                    .id(7L).userId(1L).scopeTag("ALL").build()));
            var history = new java.util.ArrayList<MessageEntity>();
            history.add(MessageEntity.builder().id(1L).sessionId(7L).userId(1L).role("USER").status("DONE").content(anchor).build());
            if (structured) {
                var state = ConversationState.plan(1, "ALL", anchor, ChatIntentRouter.Route.KNOWLEDGE,
                        false, null, List.of()).document(2, "Agent 笔记");
                history.add(MessageEntity.builder().id(2L).sessionId(7L).userId(1L).role("ASSISTANT").status("DONE")
                        .content("已完成回答").conversationStateJson(state.json()).build());
            }
            when(sessions.listRecentMessages(7L, 16)).thenReturn(history);
            when(sessions.saveMessage(eq(7L), eq(1L), anyString(), anyString(), anyString(), nullable(String.class)))
                    .thenAnswer(call -> MessageEntity.builder().id("USER".equals(call.getArgument(2)) ? 10L : 11L)
                            .sessionId(7L).userId(1L).role(call.getArgument(2)).content(call.getArgument(3)).build());
            when(sessions.saveMessage(eq(7L), eq(1L), anyString(), anyString(), anyString(), nullable(String.class), isNull(), anyString()))
                    .thenAnswer(call -> MessageEntity.builder().id("USER".equals(call.getArgument(2)) ? 10L : 11L)
                            .sessionId(7L).userId(1L).role(call.getArgument(2))
                            .content(call.getArgument(3)).conversationStateJson(call.getArgument(7)).build());
            AuthService auth = mock(AuthService.class);
            when(auth.getLlmConfigRaw(1L)).thenReturn(new AuthService.LlmConfig("https://model.invalid", "test", "test-model"));
            TagService tags = mock(TagService.class);
            when(tags.resolveScopeTags(1L, "ALL")).thenReturn(Set.of("Java"));
            AgentChatService agents = mock(AgentChatService.class);
            UsageCollector usage = mock(UsageCollector.class);
            var knowledge = new KbChatService(new AgentArmoryService(new DefaultArmoryFactory(answers, Map.of())),
                    "test-model", usage, ChatTestSupport.executions());
            var mvc = MockMvcBuilders.standaloneSetup(new ChatController(ChatTestSupport.chats(agents, knowledge,
                    new ChatIntentRouter(), mock(DocumentReadPort.class), sessions, tags, usage, auth))).build();

            var initial = mvc.perform(post("/api/chat/stream").requestAttr(AuthAttributes.AUTH_USER_ID, 1L)
                            .contentType("application/json").content(new com.fasterxml.jackson.databind.ObjectMapper()
                                    .writeValueAsString(Map.of("message", question, "mode", mode, "sessionId", "7"))))
                    .andExpect(request().asyncStarted()).andReturn();
            initial.getAsyncResult(5000);
            var response = mvc.perform(asyncDispatch(initial)).andExpect(status().isOk()).andReturn();
            String sse = response.getResponse().getContentAsString(StandardCharsets.UTF_8);
            assertTrue(sse.contains("\"citations\""), sse);
            assertTrue(sse.contains("达到步数上限则结束"), sse);
            assertTrue(sse.contains("\"done\":true"), sse);
            assertFalse(sse.contains("\"miss\":true"), sse);
            assertFalse(sse.contains("OTHER_DOCUMENT_SENTINEL"), sse);
            String query = anchor + (structured ? "\n【当前资料】Agent 笔记" : "") + "\n" + question;
            verify(search).search(eq(query), anyInt(), anyDouble(), eq(1L), eq(List.of("Java")));
            verify(model, times(1)).stream(any(), anyList());
            verify(model, never()).generate(any(), anyList(), any());
            verifyNoInteractions(agents);
            verify(sessions).saveMessage(eq(7L), eq(1L), eq("USER"), eq(question), eq("DONE"), isNull(), isNull(),
                    eq(cn.ray.application.agent.context.ConversationState.PENDING_MARKER));
            verify(sessions).saveMessage(eq(7L), eq(1L), eq("ASSISTANT"), contains("达到步数上限则结束"),
                    eq("DONE"), contains("chunkId"), isNull(), anyString());
        }
    }
}
