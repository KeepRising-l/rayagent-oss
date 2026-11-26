package cn.ray.runtime.trigger.http.chat;

import cn.ray.application.attachment.*;
import cn.ray.application.agent.context.*;
import cn.ray.application.agent.memory.MemoryService;
import cn.ray.application.agent.route.ChatIntentRouter;
import cn.ray.application.agent.service.*;
import cn.ray.application.agent.lifecycle.FinalizeNode;
import cn.ray.application.identity.service.AuthService;
import cn.ray.application.kb.port.EmbeddingPort;
import cn.ray.application.kb.service.answer.KbChatService;
import cn.ray.application.session.model.*;
import cn.ray.application.session.service.SessionService;
import cn.ray.application.tag.TagService;
import cn.ray.application.usage.service.UsageCollector;
import cn.ray.domain.agent.adapter.port.*;
import cn.ray.domain.agent.model.message.*;
import cn.ray.domain.agent.model.valobj.ModelConfig;
import cn.ray.domain.agent.service.armory.*;
import cn.ray.domain.agent.service.armory.factory.DefaultArmoryFactory;
import cn.ray.domain.knowledge.adapter.port.DocumentReadPort;
import cn.ray.runtime.infrastructure.adapter.port.document.TikaDocumentParser;
import cn.ray.runtime.infrastructure.storage.file.LocalChatAttachmentStore;
import cn.ray.runtime.trigger.http.common.GlobalExceptionHandler;
import cn.ray.runtime.trigger.http.common.auth.AuthAttributes;
import cn.ray.runtime.support.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.Flow;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 真上传/磁盘存储/解析/上下文/Agent/SSE；模型是可观测的脚本替身。 */
class ChatAttachmentFlowTest {
    @TempDir Path root;
    private final ObjectMapper json = new ObjectMapper();
    private final List<MessageEntity> saved = new ArrayList<>();
    private final List<List<ModelMessage>> inputs = new ArrayList<>();
    private ChatAttachmentService attachments;
    private MockMvc mvc;

    @BeforeEach void setup() {
        attachments = new ChatAttachmentService(new LocalChatAttachmentStore(root.toString()), new TikaDocumentParser());
        var sessions = mock(SessionService.class);
        when(sessions.getSession(7L, 1L)).thenReturn(Optional.of(SessionEntity.builder().id(7L).userId(1L).mode("AGENT").scopeTag("ALL").build()));
        when(sessions.listMessages(7L)).thenAnswer(call -> List.copyOf(saved));
        when(sessions.saveMessage(anyLong(), anyLong(), anyString(), anyString(), anyString(), any()))
                .thenAnswer(call -> save(call.getArgument(2), call.getArgument(3), null));
        when(sessions.saveMessage(anyLong(), anyLong(), anyString(), anyString(), anyString(), any(), any()))
                .thenAnswer(call -> save(call.getArgument(2), call.getArgument(3), call.getArgument(6)));
        when(sessions.saveMessage(anyLong(), anyLong(), anyString(), anyString(), anyString(), any(), any(), any()))
                .thenAnswer(call -> {
                    var message = save(call.getArgument(2), call.getArgument(3), call.getArgument(6));
                    message.setConversationStateJson(call.getArgument(7));
                    return message;
                });
        var summaries = mock(ContextSummaryRepository.class);
        when(summaries.find(anyLong(), anyLong())).thenReturn(Optional.empty());
        var auth = mock(AuthService.class);
        when(auth.getLlmConfigRaw(1L)).thenReturn(new AuthService.LlmConfig("https://model.example.test", "test", "vision-test"));
        ModelPort model = new ModelPort() {
            public String generate(ModelConfig config, List<ModelMessage> messages) { throw new AssertionError("附件不应触发模型路由或摘要"); }
            public Flow.Publisher<ModelChunk> stream(ModelConfig config, List<ModelMessage> messages) {
                assertTrue(config.getTools() == null || config.getTools().isEmpty(), "附件阅读不授权联网工具");
                inputs.add(List.copyOf(messages));
                return subscriber -> subscriber.onSubscribe(new Flow.Subscription() {
                    boolean done;
                    public void request(long count) { if (!done) { done = true; subscriber.onNext(ModelChunk.builder().content("答案：2").build()); subscriber.onComplete(); } }
                    public void cancel() { done = true; }
                });
            }
        };
        var agent = new AgentChatService(model, mock(WebSearchPort.class), new MemoryService(new TestMemoryRepository(), mock(EmbeddingPort.class)),
                new ConversationContextService(sessions, summaries, model, attachments), 131072, new AgentArmoryService(new DefaultArmoryFactory(null, Map.of())));
        var usage = mock(UsageCollector.class);
        var chat = new ChatApplicationService(agent, mock(KbChatService.class), new ChatIntentRouter(), mock(DocumentReadPort.class),
                sessions, mock(TagService.class), auth, ChatTestSupport.executions(), new FinalizeNode(sessions, usage), Runnable::run, attachments);
        mvc = MockMvcBuilders.standaloneSetup(new ChatController(chat), new ChatAttachmentController(attachments))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    private MessageEntity save(String role, String content, String metadata) {
        var message = MessageEntity.builder().id((long)saved.size() + 1).sessionId(7L).userId(1L).role(role).content(content)
                .status("DONE").attachmentsJson(metadata).build(); saved.add(message); return message;
    }

    private String upload(String name, byte[] bytes) throws Exception {
        String body = mvc.perform(multipart("/api/chat/attachments").file(new MockMultipartFile("file", name, "application/octet-stream", bytes))
                .requestAttr(AuthAttributes.AUTH_USER_ID, 1L)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertEquals(200, json.readTree(body).path("code").asInt());
        return json.readTree(body).path("data").path("id").asText();
    }

    private String chat(String message, List<String> ids) throws Exception {
        var started = mvc.perform(post("/api/chat/stream").requestAttr(AuthAttributes.AUTH_USER_ID, 1L).contentType("application/json")
                .content(json.writeValueAsString(Map.of("message", message, "mode", "direct", "sessionId", "7", "attachmentIds", ids, "userId", 2))))
                .andExpect(request().asyncStarted()).andReturn();
        started.getAsyncResult(5000);
        return mvc.perform(asyncDispatch(started)).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    @Test void documentsAndImagesReachModelAndAreRestoredOnFollowup() throws Exception {
        String document = upload("题目.txt", "题目：1+1等于多少？".getBytes(StandardCharsets.UTF_8));
        byte[] png = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jHfsAAAAASUVORK5CYII=");
        String image = upload("题图.png", png);
        assertTrue(chat("请解题", List.of(document, image)).contains("答案：2"));
        ModelMessage first = inputs.get(0).get(inputs.get(0).size() - 1);
        assertTrue(first.getContent().contains("1+1等于多少"));
        assertEquals("data:image/png;base64," + Base64.getEncoder().encodeToString(png), first.getImageUrls().get(0));
        assertEquals("请解题", saved.get(0).getContent());
        assertEquals(2, ChatAttachmentService.metadata(saved.get(0).getAttachmentsJson()).size());
        assertFalse(saved.get(0).getAttachmentsJson().contains("base64"));
        chat("再解释一遍", List.of());
        assertTrue(inputs.get(1).stream().anyMatch(m -> m.getContent().contains("1+1等于多少") && m.getImageUrls() != null && m.getImageUrls().size() == 1));
        assertEquals("请解题", saved.get(0).getContent(), "历史恢复不应修改持久化原文");
        assertArrayEquals(png, new LocalChatAttachmentStore(root.toString()).read(1L, image).bytes());
    }

    @Test void attachmentsCannotBeReadOrSubmittedByAnotherUser() throws Exception {
        String id = upload("题目.txt", "1+1=?".getBytes(StandardCharsets.UTF_8));
        mvc.perform(get("/api/chat/attachments/" + id).requestAttr(AuthAttributes.AUTH_USER_ID, 2L)).andExpect(jsonPath("$.code").value(400));
        assertThrows(IllegalArgumentException.class, () -> attachments.resolve(2L, "读取", List.of(id)));
        assertThrows(IllegalArgumentException.class, () -> attachments.read(1L, "../../secret"));
    }

    @Test void unsupportedEmptyOversizeAndDuplicateFilesFailExplicitly() {
        assertThrows(IllegalArgumentException.class, () -> attachments.upload(1L, "x.exe", new byte[]{1,2,3}));
        assertThrows(IllegalArgumentException.class, () -> attachments.upload(1L, "x.txt", new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> attachments.upload(1L, "x.txt", new byte[ChatAttachmentService.MAX_BYTES + 1]));
        var file = attachments.upload(1L, "x.txt", "题目".getBytes(StandardCharsets.UTF_8));
        assertThrows(IllegalArgumentException.class, () -> attachments.resolve(1L, "读取", List.of(file.id(), file.id())));
    }

    @Test void pdfAndWordQuestionsAreParsed() throws Exception {
        var wordBytes = new java.io.ByteArrayOutputStream();
        try (var document = new org.apache.poi.xwpf.usermodel.XWPFDocument()) {
            document.createParagraph().createRun().setText("Question: 2 + 3 = ?");
            document.write(wordBytes);
        }
        String wordId = upload("questions.docx", wordBytes.toByteArray());
        assertTrue(attachments.resolve(1L, "请解题", List.of(wordId)).prompt().contains("2 + 3"));
        var pdfBytes = new java.io.ByteArrayOutputStream();
        try (var document = new org.apache.pdfbox.pdmodel.PDDocument()) {
            var page = new org.apache.pdfbox.pdmodel.PDPage(); document.addPage(page);
            try (var content = new org.apache.pdfbox.pdmodel.PDPageContentStream(document, page)) {
                content.beginText(); content.setFont(org.apache.pdfbox.pdmodel.font.PDType1Font.HELVETICA, 12);
                content.newLineAtOffset(40, 700); content.showText("Question: 3 + 4 = ?"); content.endText();
            }
            document.save(pdfBytes);
        }
        String pdfId = upload("questions.pdf", pdfBytes.toByteArray());
        assertTrue(attachments.resolve(1L, "请解题", List.of(pdfId)).prompt().contains("3 + 4"));
    }

    @Test void restoreMissingOrCorruptedHistoricalAttachmentDegradesGracefully() throws Exception {
        String id = upload("old-notes.txt", "第一行笔记内容".getBytes(StandardCharsets.UTF_8));
        var resolved = attachments.resolve(1L, "基于上次继续", List.of(id));
        String meta = ChatAttachmentService.metadata(resolved.files());
        java.nio.file.Files.deleteIfExists(root.resolve("1").resolve(id));
        // 若按 LocalChatAttachmentStore 内部子路径删不中，也一并清理所有已落盘文件
        try (var walk = java.nio.file.Files.walk(root)) {
            for (Path p : walk.filter(java.nio.file.Files::isRegularFile).toList()) {
                java.nio.file.Files.deleteIfExists(p);
            }
        }

        var missing = attachments.restore(1L, "继续追问", meta);
        assertTrue(missing.prompt().contains("继续追问"));
        assertTrue(missing.prompt().contains("历史附件文件已丢失"));

        var corrupted = attachments.restore(1L, "再看一遍", "{broken-json");
        assertTrue(corrupted.prompt().contains("再看一遍"));
        assertTrue(corrupted.prompt().contains("历史附件信息已损坏"));
    }
}
