package cn.ray.runtime.trigger.http.session;

import cn.ray.application.content.MessageContent;
import cn.ray.application.session.model.SessionEntity;
import cn.ray.application.session.model.MessageEntity;
import cn.ray.application.session.port.SessionRepository;
import cn.ray.application.session.port.MessageRepository;
import cn.ray.application.session.service.SessionService;
import cn.ray.runtime.trigger.http.common.auth.AuthAttributes;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.*;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ContentBlocksTest {
    private final ObjectMapper json = new ObjectMapper();
    private JsonNode fixture;
    private String content;
    private final SessionRepository sessions = mock(SessionRepository.class);
    private final MessageRepository messages = mock(MessageRepository.class);
    private SessionService service;
    private MockMvc mvc;
    private AtomicReference<String> persisted;

    @BeforeEach void setup() throws Exception {
        fixture = json.readTree(Files.readString(Path.of("../ray-agent-fronted/scripts/fixtures/content-blocks.json")));
        content = "开始正文\n```ray-content\n" + fixture + "\n```\n结尾正文";
        persisted = new AtomicReference<>(content);
        when(sessions.findById(9L)).thenReturn(Optional.of(SessionEntity.builder().id(9L).userId(7L).status("ACTIVE").build()));
        when(messages.findBySessionId(9L)).thenAnswer(inv -> List.of(MessageEntity.builder().id(42L).sessionId(9L).userId(7L)
                .role("ASSISTANT").content(persisted.get()).status("DONE").citationsJson("[{\"documentId\":8}]").build()));
        when(messages.compareAndSetContent(eq(42L), eq(9L), eq(7L), anyString(), anyString()))
                .thenAnswer(inv -> persisted.compareAndSet(inv.getArgument(3), inv.getArgument(4)));
        service = new SessionService(sessions, messages);
        mvc = MockMvcBuilders.standaloneSetup(new SessionController(service)).build();
    }

    @Test void sharedFixturesValidateOnServerAndBrokenDataRemainsReadable() {
        assertEquals(10, MessageContent.blocks(content).size());
        fixture.path("blocks").forEach(b -> assertTrue(MessageContent.valid(b), b.path("type").asText()));
        for (String raw : List.of("旧 Markdown", "```ray-content\n{bad}\n```", "```ray-content\n{\"version\":2,\"blocks\":[]}\n```"))
            assertEquals(raw, MessageContent.prepareGenerated(raw));
        ObjectNode bad = (ObjectNode)fixture.path("blocks").get(5).deepCopy();
        bad.put("value", 101); assertFalse(MessageContent.valid(bad));
        bad.put("value", 50).put("basis", "guess"); assertFalse(MessageContent.valid(bad));
        ObjectNode link = (ObjectNode)fixture.path("blocks").get(4).deepCopy();
        for (String url : List.of("javascript:alert(1)", "data:text/html,x", "/relative", "https://u:p@example.com", "https://exa\nmple.com")) {
            link.put("url", url); assertFalse(MessageContent.valid(link), url);
        }
        link.put("url", "https://example.test/source").put("source", "web_search");
        assertTrue(MessageContent.valid(link));
        link.put("source", "unknown");
        assertFalse(MessageContent.valid(link));
    }

    @Test void generatedQuizCannotForgeSubmittedState() {
        ObjectNode quiz = (ObjectNode)fixture.path("blocks").get(6);
        quiz.put("selectedOptionId", "a").put("submitted", true);
        String cleaned = MessageContent.prepareGenerated("```ray-content\n" + fixture + "\n```\n");
        var q = MessageContent.blocks(cleaned).stream().filter(b -> b.block().path("type").asText().equals("quiz")).findFirst().orElseThrow();
        assertFalse(q.block().has("submitted")); assertFalse(q.block().has("selectedOptionId"));
    }

    @Test void actualSessionApiSubmitsAndReloadsSelectionWithoutLosingTextOrCitations() throws Exception {
        String result = mvc.perform(post("/api/sessions/9/messages/42/quiz").requestAttr(AuthAttributes.AUTH_USER_ID, 7L)
                .contentType(MediaType.APPLICATION_JSON).content("{\"blockId\":\"part0-quiz\",\"optionId\":\"b\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(200)).andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(json.readTree(result).path("data").path("prompt").asText().contains("约 3 秒"));
        String history = mvc.perform(get("/api/sessions/9/messages").requestAttr(AuthAttributes.AUTH_USER_ID, 7L))
                .andExpect(jsonPath("$.code").value(200)).andExpect(jsonPath("$.data[0].id").value(42))
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        JsonNode msg = json.readTree(history).path("data").get(0);
        String saved = msg.path("content").asText();
        assertTrue(saved.startsWith("开始正文")); assertTrue(saved.endsWith("结尾正文"));
        assertEquals("[{\"documentId\":8}]", msg.path("citations").asText());
        var quiz = MessageContent.blocks(saved).stream().filter(b -> b.id().equals("part0-quiz")).findFirst().orElseThrow().block();
        assertTrue(quiz.path("submitted").asBoolean()); assertEquals("b", quiz.path("selectedOptionId").asText());
        assertThrows(IllegalArgumentException.class, () -> service.submitQuiz(9L, 7L, 42L, "part0-quiz", "a"));
    }

    @Test void foreignSessionInvalidOptionAndStaleWriteCannotChangeSavedQuiz() {
        assertThrows(IllegalArgumentException.class, () -> service.submitQuiz(9L, 99L, 42L, "part0-quiz", "b"));
        assertThrows(IllegalArgumentException.class, () -> service.submitQuiz(9L, 7L, 42L, "part0-quiz", "fake"));
        assertThrows(IllegalArgumentException.class, () -> service.submitQuiz(9L, 7L, 42L, "part0-html", "b"));
        assertEquals(content, persisted.get());
        when(messages.compareAndSetContent(any(),any(),any(),anyString(),anyString())).thenReturn(false);
        assertThrows(IllegalArgumentException.class, () -> service.submitQuiz(9L, 7L, 42L, "part0-quiz", "b"));
    }

    @Test void assistantSaveKeepsStructuredContentInExistingStorageContract() {
        when(messages.save(any())).thenAnswer(inv -> { MessageEntity m=inv.getArgument(0); m.setId(43L); return m; });
        var saved=service.saveMessage(9L,7L,"ASSISTANT",content,"DONE","[]");
        assertEquals(43L,saved.getId()); assertEquals(content,saved.getContent()); assertEquals("[]",saved.getCitationsJson());
        assertEquals(10,MessageContent.blocks(saved.getContent()).size());
    }
}
