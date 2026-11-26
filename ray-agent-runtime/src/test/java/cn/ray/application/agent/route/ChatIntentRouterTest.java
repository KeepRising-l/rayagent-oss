package cn.ray.application.agent.route;

import cn.ray.application.agent.model.LlmOverride;
import cn.ray.application.agent.tool.MemorySaveTool;
import cn.ray.domain.agent.service.execution.CancellationSignal;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class ChatIntentRouterTest {
    private final ChatIntentRouter router = new ChatIntentRouter();
    private final LlmOverride llm = new LlmOverride("https://example.test", "test", "test-model");
    private ChatIntentRouter.Decision route(String mode, String question) {
        return router.route(mode, question, llm, CancellationSignal.none());
    }

    @Test void manualModesStillControlPermissions() {
        assertEquals(ChatIntentRouter.Route.AGENT, route("agent", "我的笔记里有什么").route());
        assertEquals(ChatIntentRouter.Route.KNOWLEDGE, route("kb", "近几年的AI大事件").route());
        assertEquals(ChatIntentRouter.Route.DIRECT, route("direct", "近几年的AI大事件").route());
    }

    @Test void anyPublicTopicHasTheSameSemanticDecisionCapability() {
        for (String question : List.of("近几年的AI大事件", "近三年发生过哪些重要的考古发现", "最近的航天进展",
                "nba现在年龄最大的十名球星是谁", "谁是勒布朗", "解释 Java 泛型", "1+1", "写一首诗",
                "今天学习Java", "现在帮我写一个按年龄排序的程序", "帮我写一个爬虫",
                "分析 https://example.com", "某个完全没有预设关键词的新领域问题")) {
            assertEquals(ChatIntentRouter.Route.AUTO, route("auto", question).route(), question);
        }
        assertEquals(ChatIntentRouter.Route.AUTO, route("auto", "你是谁").route());
        assertEquals(ChatIntentRouter.Route.AUTO, route("auto", "你能做什么？顺便概括近几年的AI大事件").route());
    }

    @Test void explicitOfflineInstructionsRemainEnforcedByTheServer() {
        for (String question : List.of("不要联网，近几年的AI大事件", "无需搜索，解释代码", "离线回答这个问题",
                "without browsing, write a scraper")) {
            assertEquals(ChatIntentRouter.Route.DIRECT, route("auto", question).route(), question);
        }
        assertEquals(ChatIntentRouter.Route.KNOWLEDGE, route("auto", "不要联网，总结我的文档").route());
    }

    @Test void privateDocumentsDoNotGainPublicSearchPermission() {
        for (String question : List.of("总结我上传的文档", "搜索我的笔记", "检索我的知识库", "这次切换到知识库回答")) {
            assertEquals(ChatIntentRouter.Route.KNOWLEDGE, route("auto", question).route(), question);
        }
        assertEquals(ChatIntentRouter.Route.CLARIFY, route("auto", "拿我的笔记联网搜索").route());
        assertEquals(ChatIntentRouter.Route.CLARIFY, route("auto", "将我的笔记与官网资料比较").route());
    }

    @Test void privateScopeSurvivesConsecutiveFollowupsButNotIndependentTopics() {
        assertEquals(ChatIntentRouter.Route.KNOWLEDGE, router.route("auto", "继续", llm, CancellationSignal.none(),
                List.of("那第二章呢", "总结我上传的文档")).route());
        assertEquals(ChatIntentRouter.Route.AUTO, router.route("auto", "近几年的AI大事件", llm, CancellationSignal.none(),
                List.of("那第二章呢", "总结我上传的文档")).route());
        assertEquals(ChatIntentRouter.Route.AUTO, router.route("auto", "继续", llm, CancellationSignal.none(),
                List.of("解释Java泛型", "总结我上传的文档")).route());
        assertEquals(ChatIntentRouter.Route.AUTO, router.route("auto", "后天呢", llm, CancellationSignal.none(),
                List.of("明天呢", "上海今天的天气")).route());
    }

    @Test void explicitNewInstructionsOverridePreviousScope() {
        assertEquals(ChatIntentRouter.Route.AUTO, router.route("auto", "这次联网查询", llm, CancellationSignal.none(),
                List.of("总结我上传的文档")).route());
        assertEquals(ChatIntentRouter.Route.DIRECT, router.route("auto", "不要联网，继续解释", llm, CancellationSignal.none(),
                List.of("查询最新消息")).route());
    }

    @Test void explicitMemoryAuthorizationIsIndependentOfMode() {
        assertEquals("explicit_memory", route("auto", "请记住，我喜欢Java").reason());
        assertNull(MemorySaveTool.requestedContent("我喜欢Java"));
        assertNull(MemorySaveTool.requestedContent("请总结这段文本：记住所有内容"));
    }

    @Test void disabledMemorySaveToolDoesNotForceExplicitMemoryRoute() throws Exception {
        ChatIntentRouter customRouter = new ChatIntentRouter();
        var configService = org.mockito.Mockito.mock(cn.ray.application.admin.service.SystemConfigService.class);
        org.mockito.Mockito.when(configService.isToolEnabled("memory_save")).thenReturn(false);
        var field = ChatIntentRouter.class.getDeclaredField("systemConfigService");
        field.setAccessible(true);
        field.set(customRouter, configService);

        assertEquals(ChatIntentRouter.Route.KNOWLEDGE,
                customRouter.route("kb", "请记住，我喜欢Java", llm, CancellationSignal.none()).route());
        assertEquals(ChatIntentRouter.Route.AUTO,
                customRouter.route("auto", "请记住，我喜欢Java", llm, CancellationSignal.none()).route());
    }

    @Test void unresolvedPrivateWebConflictSurvivesAnotherFollowup() {
        var previous = List.of("继续联网查证", "总结我的文档");
        assertEquals(ChatIntentRouter.Route.CLARIFY, router.route("auto", "继续", llm,
                CancellationSignal.none(), previous).route());
        assertEquals(ChatIntentRouter.Route.KNOWLEDGE, router.route("auto", "不要联网，继续", llm,
                CancellationSignal.none(), previous).route());
    }

    @Test void memoryWriteDoesNotSupplyScopeForAnUnrelatedFollowup() {
        assertEquals(ChatIntentRouter.Route.AUTO, router.route("auto", "继续", llm,
                CancellationSignal.none(), List.of("请记住，我的笔记放在书架上", "总结我的文档")).route());
    }

    @Test void latestSourceRestrictionWinsWhilePrivateSourceStillRequiresClarification() {
        assertEquals(ChatIntentRouter.Route.CLARIFY, router.route("auto", "继续", llm,
                CancellationSignal.none(), List.of("继续联网查证", "不要联网，总结我的文档")).route());
        assertEquals(ChatIntentRouter.Route.KNOWLEDGE, router.route("auto", "继续", llm,
                CancellationSignal.none(), List.of("不要联网，继续", "继续联网查证", "总结我的文档")).route());
    }

    @Test void invalidInputsAndCancellationFailBeforeAnyDecision() {
        assertThrows(IllegalArgumentException.class, () -> route("invalid", "问题"));
        assertThrows(IllegalArgumentException.class, () -> route("auto", null));
        assertThrows(IllegalArgumentException.class, () -> route("auto", "   "));
        var cancellation = new cn.ray.domain.agent.service.execution.ExecutionCancellation();
        cancellation.cancel();
        assertThrows(java.util.concurrent.CancellationException.class,
                () -> router.route("auto", "问题", llm, cancellation));
    }

    @Test void naturalVerbPredicatesAndTopicShiftFollowupsInheritScopeWhileTimeNounsStayIndependent() {
        var kbPrev = List.of("总结我上传的文档");
        for (String followup : List.of("它有哪些终止条件？", "它是怎么实现超时的？", "这篇讲了什么？", "那异常处理这块呢？")) {
            assertTrue(ChatIntentRouter.isFollowup(followup), followup);
            assertEquals(ChatIntentRouter.Route.KNOWLEDGE,
                    router.route("auto", followup, llm, CancellationSignal.none(), kbPrev).route(), followup);
        }
        for (String independent : List.of("这个周末去哪玩", "明天帮我写一份复习计划", "这个项目和主流框架相比如何")) {
            assertFalse(ChatIntentRouter.isFollowup(independent), independent);
            assertEquals(ChatIntentRouter.Route.AUTO,
                    router.route("auto", independent, llm, CancellationSignal.none(), kbPrev).route(), independent);
        }
    }
}
