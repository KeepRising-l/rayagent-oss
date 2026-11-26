package cn.ray.application.kb.service.rag;

import cn.ray.application.session.model.MessageEntity;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.*;

class KnowledgeQueryContextTest {
    @Test void pronounRetrievalKeepsOriginalTopicAndCurrentQuestion() {
        var resolved = KnowledgeQueryContext.resolve("它的终止条件有哪些", List.of(question(1, "ReactLoopAgent 如何执行")));
        assertEquals("ReactLoopAgent 如何执行\n它的终止条件有哪些", resolved.retrievalQuery());
        assertEquals(1L, resolved.anchorMessageId());
    }

    @Test void consecutiveFollowupsKeepIntermediateChapterAndNearestTopic() {
        var resolved = KnowledgeQueryContext.resolve("详细一点", List.of(
                question(3, "继续讲"), question(2, "那第二章呢"), question(1, "概括并发编程笔记"),
                question(0, "更早的无关话题")));
        assertEquals("概括并发编程笔记\n那第二章呢\n继续讲\n详细一点", resolved.retrievalQuery());
        assertEquals(1L, resolved.anchorMessageId());
    }

    @Test void independentQuestionDoesNotCopyPreviousTopic() {
        assertNull(KnowledgeQueryContext.resolve("这个周末有什么电影上映", List.of(question(1, "总结我的文档"))).retrievalQuery());
    }

    @Test void missingTopicAndMemoryWriteDoNotInventAnAnchor() {
        assertNull(KnowledgeQueryContext.resolve("继续", List.of()).retrievalQuery());
        assertNull(KnowledgeQueryContext.resolve("继续", List.of(question(1, "详细一点"))).retrievalQuery());
        assertNull(KnowledgeQueryContext.resolve("继续", List.of(
                question(2, "请记住，我喜欢 Java"), question(1, "总结我的笔记"))).retrievalQuery());
    }

    @Test void topicOutsideSixQuestionsIsNotLoaded() {
        var history = new java.util.ArrayList<>(LongStream.range(1, 7).mapToObj(id -> question(id, "继续")).toList());
        history.add(question(0, "不应读取的旧话题"));
        assertNull(KnowledgeQueryContext.resolve("举个例子", history).retrievalQuery());
    }

    @Test void longAnchorIsBoundedAndUnicodeCharactersRemainWhole() {
        String anchor = "主题" + "😀".repeat(600);
        var resolved = KnowledgeQueryContext.resolve("继续", List.of(question(1, anchor)));
        String expectedAnchor = "主题" + "😀".repeat(510);
        assertEquals(expectedAnchor + "\n继续", resolved.retrievalQuery());
    }

    private static MessageEntity question(long id, String content) {
        return MessageEntity.builder().id(id).content(content).build();
    }
}
