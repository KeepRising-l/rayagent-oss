package cn.ray.agent.service.chat;

import cn.ray.agent.client.LlmClient;
import cn.ray.agent.client.TavilyClient;
import cn.ray.agent.common.StreamCancelToken;
import cn.ray.agent.entity.ChatMessageEntity;
import cn.ray.agent.model.LlmMessage;
import cn.ray.agent.service.chat.tool.WebSearchTool;
import cn.ray.agent.service.session.SessionService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ChatSteeringAndMediaFlowTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private WebSearchTool webSearchTool;

    @Autowired
    private ChatService chatService;

    @Autowired
    private SessionService sessionService;

    @MockBean
    private TavilyClient tavilyClient;

    @MockBean
    private LlmClient llmClient;

    @Test
    void webSearchToolReturnsBothResultsAndRealImageUrls() {
        when(tavilyClient.searchWithImages(eq("北极熊"), anyInt(), eq(true))).thenReturn(
                new TavilyClient.SearchResponse(
                        List.of(new TavilyClient.SearchHit("北极熊百科", "https://example.org/polar", "北极熊生活在北极冰原。", 0.92)),
                        List.of(new TavilyClient.SearchImage("https://cdn.example.org/polar-bear.jpg", "雪地里的北极熊"))
                )
        );

        var res = webSearchTool.execute("{\"query\":\"北极熊\"}");
        assertTrue(res.contentForModel().contains("\"available\":true"));
        assertTrue(res.contentForModel().contains("https://cdn.example.org/polar-bear.jpg"));
        assertTrue(res.contentForModel().contains("雪地里的北极熊"));
        assertEquals(1, res.citations().size());
    }

    @Test
    void midTurnSteeringInterruptsCurrentLlmStepAndPivotsOnSameSseStream() throws Exception {
        CountDownLatch step1Started = new CountDownLatch(1);
        CountDownLatch completed = new CountDownLatch(1);
        AtomicInteger callCount = new AtomicInteger(0);
        AtomicLong capturedSessionId = new AtomicLong(0);
        List<Object> sseEvents = new CopyOnWriteArrayList<>();

        when(llmClient.streamChat(anyString(), anyList(), anyList(), any(), any(StreamCancelToken.class)))
                .thenAnswer(invocation -> {
                    String sysPrompt = invocation.getArgument(0);
                    @SuppressWarnings("unchecked")
                    List<LlmMessage> msgs = invocation.getArgument(1);
                    @SuppressWarnings("unchecked")
                    Consumer<String> onDelta = invocation.getArgument(3);
                    StreamCancelToken stepToken = invocation.getArgument(4);

                    // 验证富文本渲染提示词已注入
                    assertTrue(sysPrompt.contains("ray-content"));
                    assertTrue(sysPrompt.contains("image_gallery"));

                    int n = callCount.incrementAndGet();
                    if (n == 1) {
                        if (onDelta != null) {
                            onDelta.accept("先讲一段长背景…");
                        }
                        step1Started.countDown();
                        long deadline = System.currentTimeMillis() + 3000;
                        while (System.currentTimeMillis() < deadline && !stepToken.isCancelled()) {
                            Thread.sleep(15);
                        }
                        return new LlmClient.StreamResult("先讲一段长背景…", List.of(), "cancelled");
                    }

                    // 第 2 步上下文必须包含刚才实时注入的引导消息
                    boolean sawSteer = msgs.stream().anyMatch(m ->
                            "user".equals(m.getRole()) && m.getContent() != null && m.getContent().contains("直接给我展示北极熊图片"));
                    assertTrue(sawSteer, "第二步 LLM 上下文必须包含用户的实时引导指令");

                    String pivoted = "好的，直接给你展示北极熊图片！";
                    if (onDelta != null) {
                        onDelta.accept(pivoted);
                    }
                    return new LlmClient.StreamResult(pivoted, List.of(), "stop");
                });

        StreamCancelToken sseCancelToken = new StreamCancelToken();
        ChatEventSink fakeSink = new ChatEventSink() {
            @Override
            public void send(Object payload) {
                sseEvents.add(payload);
                if (payload instanceof Map<?, ?> map && map.get("session_id") instanceof Number num) {
                    capturedSessionId.set(num.longValue());
                }
            }

            @Override
            public void startHeartbeat(long sessionId) {
            }

            @Override
            public void complete() {
                completed.countDown();
            }

            @Override
            public StreamCancelToken cancelToken() {
                return sseCancelToken;
            }
        };

        chatService.streamChat(1L, null, "agent", "介绍下北极熊", fakeSink);

        assertTrue(step1Started.await(3, TimeUnit.SECONDS), "第一步流式生成应启动");
        assertTrue(capturedSessionId.get() > 0, "应先下发 session_id");

        // 通过真实 HTTP 接口在生成中途发送实时引导
        mockMvc.perform(post("/api/chat/steer")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sessionId\":\"" + capturedSessionId.get() + "\",\"message\":\"直接给我展示北极熊图片\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.accepted").value(true));

        assertTrue(completed.await(5, TimeUnit.SECONDS), "引导后的完整流应顺利收尾");
        assertEquals(2, callCount.get(), "应中断第一步并立即发起第二步引导生成");

        boolean sawSteerApplied = sseEvents.stream().anyMatch(e -> e instanceof Map<?, ?> m && m.containsKey("steer_applied"));
        boolean sawDone = sseEvents.stream().anyMatch(e -> e instanceof Map<?, ?> m && Boolean.TRUE.equals(m.get("done")));
        assertTrue(sawSteerApplied, "SSE 应推送 steer_applied 拆分事件");
        assertTrue(sawDone, "SSE 应正常推送 done 事件");

        List<ChatMessageEntity> history = sessionService.listMessages(capturedSessionId.get());
        List<String> roles = new ArrayList<>();
        history.forEach(m -> roles.add(m.getRole()));
        assertEquals(List.of("USER", "ASSISTANT", "USER", "ASSISTANT"), roles, "数据库消息顺序应为：首问 -> 首段回答 -> 实时引导 -> 转向回答");
        assertEquals("直接给我展示北极熊图片", history.get(2).getContent());
        assertEquals("好的，直接给你展示北极熊图片！", history.get(3).getContent());
    }

    @Test
    void steerEndpointReturnsAcceptedFalseWhenSessionIsIdle() throws Exception {
        mockMvc.perform(post("/api/chat/steer")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sessionId\":\"999999\",\"message\":\"测试空闲引导\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.accepted").value(false));
    }
}
