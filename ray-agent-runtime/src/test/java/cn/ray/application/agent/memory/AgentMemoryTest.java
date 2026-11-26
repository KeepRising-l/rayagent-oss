package cn.ray.application.agent.memory;

import cn.ray.application.agent.tool.MemorySaveTool;
import cn.ray.runtime.support.TestMemoryRepository;


import cn.ray.application.kb.port.EmbeddingPort;
import cn.ray.domain.agent.model.valobj.ToolContext;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AgentMemoryTest {
    private final TestMemoryRepository repository = new TestMemoryRepository();
    private final EmbeddingPort embedding = mock(EmbeddingPort.class);
    private final MemoryService service = new MemoryService(repository, embedding);

    @Test void saveDeduplicatesAndDifferentUsersDoNotShareRecords() {
        var first = service.save(1, "我喜欢 Java", 7L);
        var duplicate = service.save(1, "  我喜欢 Java  ", 8L);
        assertEquals(first.id(), duplicate.id());
        assertEquals(1, service.list(1).size());
        assertTrue(service.list(2).isEmpty());
        assertFalse(service.update(2, first.id(), "篡改内容"));
        assertFalse(service.delete(2, first.id()));
        assertEquals("我喜欢 Java", service.list(1).get(0).content());
    }

    @Test void updateDeleteAndMarkdownUseCurrentDatabaseState() {
        var entry = service.save(1, "我喜欢 Java", null);
        assertTrue(service.update(1, entry.id(), "我偏好 Kotlin"));
        assertTrue(service.markdown(1).contains("我偏好 Kotlin"));
        assertFalse(service.markdown(2).contains("Kotlin"));
        assertTrue(service.delete(1, entry.id()));
        assertTrue(service.list(1).isEmpty());
        assertFalse(service.markdown(1).contains("Kotlin"));
    }

    @Test void embeddingOutageDoesNotLoseOriginalMemoryOrManagementAbility() {
        when(embedding.embed(anyString())).thenThrow(new IllegalStateException("服务不可用"));
        var entry = service.save(1, "我喜欢 Java 示例", null);
        assertEquals(entry.id(), service.relevant(1, "解释Java").get(0).id());
        assertTrue(service.delete(1, entry.id()));
    }

    @Test void credentialsAreRejectedBeforeEmbeddingOrPersistence() {
        assertThrows(IllegalArgumentException.class, () -> service.save(1, "我的密码是123456", null));
        assertThrows(IllegalArgumentException.class, () -> service.save(1, "API Key: sk-test-key-example", null));
        assertTrue(service.list(1).isEmpty());
        verifyNoInteractions(embedding);
    }

    @Test void toolCannotChangeUserIdentityOrTheAuthorizedContent() {
        MemorySaveTool tool = new MemorySaveTool(service, 1, 7, "我喜欢 Java");
        assertTrue(tool.execute("{\"content\":\"我喜欢 Java\"}", ToolContext.builder().userId(2L).build()).contains("false"));
        assertTrue(tool.execute("{\"content\":\"模型自行推测的事实\"}", ToolContext.builder().userId(1L).build()).contains("false"));
        assertTrue(service.list(1).isEmpty());
        assertTrue(tool.execute("{\"content\":\"我喜欢 Java\"}", ToolContext.builder().userId(1L).build()).contains("true"));
        assertEquals(1, service.list(1).size());
    }

    @Test void preferencesNeedTopicRelevanceExceptExplicitResponseStyle() {
        service.save(1, "我喜欢吃辣椒", null);
        service.save(1, "回答请用中文，尽量简洁", null);
        service.save(1, "我喜欢 Java 示例", null);
        var hits = service.relevant(1, "解释 Java 泛型", false);
        assertEquals(2, hits.size());
        assertTrue(hits.stream().anyMatch(entry -> entry.content().contains("Java")));
        assertTrue(hits.stream().anyMatch(entry -> entry.content().contains("简洁")));
        assertFalse(hits.stream().anyMatch(entry -> entry.content().contains("辣椒")));
        assertTrue(service.relevant(1, "怎么做辣椒炒肉", false).stream().anyMatch(entry -> entry.content().contains("辣椒")));
    }

    @Test void chineseTopicsMatchButCommonPhrasesAndEnglishSubstringsDoNot() {
        service.save(1, "正在学习缓存原理", null);
        service.save(1, "喜欢 JavaScript", null);
        service.save(1, "喜欢介绍美食", null);
        assertEquals(1, service.relevant(1, "解释一下缓存", false).size());
        assertTrue(service.relevant(1, "介绍 Java 泛型", false).isEmpty());
        assertTrue(service.relevant(1, "怎么回答问题", false).isEmpty());
    }

    @Test void semanticHitsAreDeduplicatedAndRestrictedToOwnedRecordsWithFourHitLimit() {
        var own = new ArrayList<cn.ray.application.agent.memory.MemoryRepository.Entry>();
        for (int i = 0; i < 6; i++) own.add(service.save(1, "Java 偏好 " + i, null));
        var foreign = service.save(2, "其他账号的 Java 偏好", null);
        var port = mock(cn.ray.application.agent.memory.MemoryRepository.class);
        when(port.list(1)).thenReturn(own);
        when(port.search(eq(1L), any(), eq(4))).thenReturn(List.of(foreign, own.get(0), own.get(0)));
        when(embedding.embed(anyString())).thenReturn(new float[1024]);
        var hits = new MemoryService(port, embedding).relevant(1, "Java", true);
        assertEquals(4, hits.size());
        assertEquals(4, hits.stream().map(entry -> entry.id()).distinct().count());
        assertFalse(hits.stream().anyMatch(entry -> entry.id() == foreign.id()));
    }
}
