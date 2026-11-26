package cn.ray.application.agent.context;

import cn.ray.application.agent.route.ChatIntentRouter;
import cn.ray.application.kb.service.rag.KnowledgeQueryContext;
import cn.ray.application.session.model.MessageEntity;
import cn.ray.domain.agent.service.execution.CancellationSignal;
import cn.ray.domain.knowledge.service.rag.CitationAssembler;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ConversationStateTest {
    @Test void snapshotsRoundTripAndRejectUnknownOrMalformedVersions() {
        var state = root();
        assertEquals(state, ConversationState.read(state.json()));
        assertNull(ConversationState.read(state.json().replace("\"version\":1", "\"version\":2")));
        assertNull(ConversationState.read("{broken"));
        assertNull(ConversationState.read("x".repeat(32769)));
        assertThrows(UnsupportedOperationException.class, () -> state.documents().clear());
    }

    @Test void longFollowupChainsKeepTheTopicAndBoundRecentQualifiers() {
        var state = root();
        for (int index = 2; index < 15; index++) {
            state = ConversationState.plan(index, "ALL", "继续讲", ChatIntentRouter.Route.KNOWLEDGE,
                    false, state, List.of());
        }
        assertEquals(1, state.topic().messageId());
        assertEquals("讲解执行循环", state.topic().question());
        assertEquals(5, state.topic().followups().size());
        var query = KnowledgeQueryContext.resolve("它的终止条件有哪些", List.of(), state);
        assertTrue(query.retrievalQuery().startsWith("讲解执行循环\n【当前资料】执行循环"));
        assertEquals(1L, query.anchorMessageId());
    }

    @Test void independentTopicsAndMemoryWritesResetObjectsAndReferences() {
        var independent = ConversationState.plan(3, "ALL", "上海今天的天气", ChatIntentRouter.Route.AUTO,
                false, root(), List.of());
        assertEquals(ConversationState.Source.PUBLIC, independent.source());
        assertEquals(3, independent.topic().messageId());
        assertTrue(independent.documents().isEmpty());
        var memory = ConversationState.plan(4, "ALL", "请记住，我喜欢 Java", ChatIntentRouter.Route.AGENT,
                false, independent, List.of());
        assertEquals(ConversationState.Source.MEMORY, memory.source());
        assertNull(memory.topic());
        assertNull(KnowledgeQueryContext.resolve("继续", List.of(), memory).retrievalQuery());
    }

    @Test void actualCitationsReplaceOldObjectsAndUnicodeBoundsRemainWhole() {
        var state = ConversationState.plan(1, "ALL", "主题" + "😀".repeat(600), ChatIntentRouter.Route.KNOWLEDGE,
                false, null, List.of()).completed(List.of(
                        new CitationAssembler.Citation(1, 1L, 22L, "😀".repeat(150), "正文", .9),
                        new CitationAssembler.Citation(2, 2L, 22L, "另一个标题", "另一片段", .8)));
        assertEquals(512, state.topic().question().codePointCount(0, state.topic().question().length()));
        assertEquals(1, state.documents().size());
        assertEquals(128, state.documents().get(0).title().codePointCount(0, state.documents().get(0).title().length()));
        var missed = state.completed(List.of());
        assertTrue(missed.documents().isEmpty());
        assertEquals(22, missed.retrievalDocument("继续").id());
        assertTrue(KnowledgeQueryContext.resolve("继续", List.of(), missed).retrievalQuery().contains("【当前资料】"));
    }

    @Test void historyUsesTheLatestQuestionDespiteOutOfOrderAnswerCompletion() {
        var recent = ConversationState.plan(5, "ALL", "解释新的主题", ChatIntentRouter.Route.DIRECT,
                false, null, List.of());
        var history = ConversationHistory.resolve(List.of(user(1), answer(7, root()), user(5), answer(6, recent)),
                1, 7, 8, "ALL");
        assertEquals(recent, history.state());
        assertEquals(5L, history.questions().get(0).getId());
    }

    @Test void scopeChangesAndUnfinishedQuestionsBlockBorrowingOlderState() {
        assertNull(ConversationHistory.resolve(List.of(user(1), answer(2, root())), 1, 7, 3, "Other").state());
        var pending = ConversationHistory.resolve(List.of(user(1), answer(2, root()), user(3)), 1, 7, 4, "ALL");
        assertNull(pending.state());
        assertTrue(pending.questions().isEmpty());
        var malformed = answer(2, root());
        malformed.setConversationStateJson("{broken");
        assertTrue(ConversationHistory.resolve(List.of(user(1), malformed), 1, 7, 3, "ALL").questions().isEmpty());
    }

    @Test void ownershipMessageBoundariesAndLegacyMessagesAreRespected() {
        var foreign = answer(2, root());
        foreign.setUserId(2L);
        var otherSession = answer(3, root());
        otherSession.setSessionId(8L);
        var future = answer(9, root());
        var cancelled = answer(4, root());
        cancelled.setStatus("CANCELLED");
        var resolved = ConversationHistory.resolve(List.of(user(1), foreign, otherSession, future, cancelled), 1, 7, 5, "ALL");
        assertNull(resolved.state());
        assertEquals(List.of(1L), resolved.questions().stream().map(MessageEntity::getId).toList());
    }

    @Test void structuredSourceControlsAutoFollowupsAndAmbiguousDocumentsClarify() {
        var router = new ChatIntentRouter();
        assertEquals(ChatIntentRouter.Route.KNOWLEDGE, router.route("auto", "继续", null,
                CancellationSignal.none(), List.of(), root()).route());
        assertEquals(ChatIntentRouter.Route.CLARIFY, router.route("auto", "继续联网查证", null,
                CancellationSignal.none(), List.of(), root()).route());
        var multiple = root().completed(List.of(
                new CitationAssembler.Citation(1, 1L, 11L, "资料一", "", .9),
                new CitationAssembler.Citation(2, 2L, 22L, "资料二", "", .8)));
        assertEquals("object_ambiguous", router.route("kb", "它的终止条件有哪些", null,
                CancellationSignal.none(), List.of(), multiple).reason());
        assertEquals(ChatIntentRouter.Route.AUTO, router.route("auto", "上海今天的天气", null,
                CancellationSignal.none(), List.of(), multiple).route());
    }

    @Test void documentSelectionUsesUniqueTitlesAndValidOrdinalsWhileKeepingInvalidChoicesPending() {
        var multiple = root().completed(List.of(
                new CitationAssembler.Citation(1, 1L, 11L, "相同标题", "", .9),
                new CitationAssembler.Citation(2, 2L, 22L, "相同标题", "", .8)));
        var pending = ConversationState.plan(2, "ALL", "它的作用是什么", ChatIntentRouter.Route.CLARIFY,
                false, multiple, List.of()).clarification("object_ambiguous");
        assertNull(pending.selectedDocument("相同标题"));
        assertEquals(22, pending.selectedDocument("第二份").id());
        assertNull(pending.selectedDocument("第9份"));
        var decision = new ChatIntentRouter().route("auto", "相同标题", null,
                CancellationSignal.none(), List.of(), pending);
        assertEquals("object_ambiguous", decision.reason());
        var next = ConversationState.plan(3, "ALL", "相同标题", decision.route(), false, pending, List.of());
        assertEquals(1, next.topic().messageId());
        assertEquals(2, next.documents().size());
        var unique = pending.document(11, "唯一标题");
        assertEquals(11, unique.selectedDocument("《唯一标题》").id());
    }

    @Test void multiDocumentCitationsClearStaleSingleCurrentDocumentAndAbortedFollowupsRecoverState() {
        var multiple = root().completed(List.of(
                new CitationAssembler.Citation(1, 1L, 22L, "资料二", "", .9),
                new CitationAssembler.Citation(2, 2L, 33L, "资料三", "", .8)));
        assertNull(multiple.currentDocument(), "本轮命中多篇文档时必须清空上一轮残留的单篇 currentDocument");
        assertNull(multiple.retrievalDocument("继续讲"), "多文档状态下普通追问不应暗中锁死到旧单篇文档");

        var abortedFollowup = MessageEntity.builder().id(3L).userId(1L).sessionId(7L)
                .role("USER").status("DONE").content("它的终止条件有哪些")
                .conversationStateJson(ConversationState.PENDING_MARKER).build();
        var cancelledAnswer = MessageEntity.builder().id(4L).userId(1L).sessionId(7L)
                .role("ASSISTANT").status("CANCELLED").content("半截").build();
        var healed = ConversationHistory.resolve(
                List.of(user(1), answer(2, root()), abortedFollowup, cancelledAnswer),
                1, 7, 5, "ALL");
        assertEquals(root(), healed.state(), "中途取消的同源追问不应擦除上一轮已确认的状态快照");
        assertEquals(List.of(1L), healed.questions().stream().map(MessageEntity::getId).toList());
    }

    private static ConversationState root() {
        return ConversationState.plan(1, "ALL", "讲解执行循环", ChatIntentRouter.Route.KNOWLEDGE,
                false, null, List.of()).document(11, "执行循环");
    }
    private static MessageEntity user(long id) {
        return MessageEntity.builder().id(id).userId(1L).sessionId(7L).role("USER").status("DONE").content("旧问题").build();
    }
    private static MessageEntity answer(long id, ConversationState state) {
        return MessageEntity.builder().id(id).userId(1L).sessionId(7L).role("ASSISTANT").status("DONE")
                .content("回答").conversationStateJson(state.json()).build();
    }
}
