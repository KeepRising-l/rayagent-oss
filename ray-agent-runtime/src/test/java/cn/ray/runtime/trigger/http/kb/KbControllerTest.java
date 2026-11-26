package cn.ray.runtime.trigger.http.kb;

import cn.ray.application.kb.service.DocumentIngestService;
import cn.ray.application.kb.ingestion.IngestionService;
import cn.ray.application.kb.ingestion.IngestionTask;
import cn.ray.application.kb.model.DocumentChunkEntity;
import cn.ray.application.kb.model.DocumentEntity;
import cn.ray.application.kb.port.DocumentChunkRepository;
import cn.ray.application.kb.port.DocumentRepository;
import cn.ray.application.tag.TagService;
import cn.ray.runtime.trigger.http.common.auth.AuthAttributes;
import cn.ray.domain.types.enums.DocumentStatus;
import cn.ray.domain.types.result.Result;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 知识库接口测试
 */
class KbControllerTest {

    private KbController kbController;

    @Mock
    private IngestionService ingestionService;

    @Mock
    private DocumentRepository<DocumentEntity> documentRepository;

    @Mock
    private DocumentChunkRepository<DocumentChunkEntity> chunkRepository;

    @Mock
    private TagService tagService;

    private static MockHttpServletRequest requestWithUser(long uid) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(AuthAttributes.AUTH_USER_ID, uid);
        return request;
    }

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        kbController = new KbController(
                ingestionService,
                documentRepository,
                chunkRepository,
                tagService
        );
        try {
            java.lang.reflect.Field maxFileSizeField =
                KbController.class.getDeclaredField("maxFileSize");
            maxFileSizeField.setAccessible(true);
            maxFileSizeField.set(kbController, 20971520L);

            java.lang.reflect.Field maxDocsField =
                KbController.class.getDeclaredField("maxDocumentsPerUser");
            maxDocsField.setAccessible(true);
            maxDocsField.set(kbController, 20);
        } catch (Exception e) {
            fail("Failed to set test configuration: " + e.getMessage());
        }
    }

    @Test
    void testUploadNormalFile() throws Exception {
        String fileName = "test.md";
        String content = "# Test Document\n\nThis is a test.";
        MultipartFile mockFile = mock(MultipartFile.class);
        when(mockFile.getOriginalFilename()).thenReturn(fileName);
        when(mockFile.getSize()).thenReturn((long) content.length());
        when(mockFile.isEmpty()).thenReturn(false);
        when(mockFile.getInputStream())
            .thenReturn(new ByteArrayInputStream(content.getBytes()));

        when(documentRepository.countByUserIdAndStatusNot(anyLong(), any()))
            .thenReturn(5L);
        when(documentRepository.findByUserIdAndTitle(anyLong(), any()))
            .thenReturn(Optional.empty());
        when(ingestionService.submit(eq(fileName), any(), eq(1L), isNull(), isNull()))
            .thenReturn(new IngestionTask.Accepted(1L, java.util.UUID.randomUUID(), 1, 0));

        Result<DocumentIngestService.IngestResult> result =
            kbController.upload(mockFile, 999L, null, false, requestWithUser(1L));

        assertTrue(result.isSuccess());
        assertNotNull(result.getData());
        assertEquals(1L, result.getData().documentId());
        assertEquals(0, result.getData().chunkCount());
        assertNotNull(result.getData().taskId());

        verify(documentRepository).countByUserIdAndStatusNot(anyLong(), any());
        verify(documentRepository).findByUserIdAndTitle(anyLong(), any());
        verify(ingestionService).submit(eq(fileName), any(), eq(1L), isNull(), isNull());
    }

    @Test
    void testUploadFileTooLarge() throws Exception {
        MultipartFile mockFile = mock(MultipartFile.class);
        when(mockFile.getOriginalFilename()).thenReturn("large.pdf");
        when(mockFile.getSize()).thenReturn(20L * 1024 * 1024 + 1);
        when(mockFile.isEmpty()).thenReturn(false);

        Result<?> result = kbController.upload(mockFile, 1L, null, false, requestWithUser(1L));

        assertFalse(result.isSuccess());
        assertEquals(400, result.getCode());
        assertTrue(result.getMessage().contains("文件大小超过限制"));
        verifyNoInteractions(ingestionService);
    }

    @Test void fileExactlyAtTwentyMbIsAccepted() throws Exception {
        MultipartFile file = mock(MultipartFile.class);
        when(file.getOriginalFilename()).thenReturn("boundary.pdf");
        when(file.getSize()).thenReturn(20L * 1024 * 1024);
        when(file.getInputStream()).thenReturn(new ByteArrayInputStream(new byte[] {1}));
        when(documentRepository.findByUserIdAndTitle(anyLong(), any())).thenReturn(Optional.empty());
        when(ingestionService.submit(eq("boundary.pdf"), any(), eq(1L), isNull(), isNull()))
                .thenReturn(new IngestionTask.Accepted(1L, java.util.UUID.randomUUID(), 1, 0));
        assertTrue(kbController.upload(file, 1L, null, false, requestWithUser(1L)).isSuccess());
        verify(ingestionService).submit(eq("boundary.pdf"), any(), eq(1L), isNull(), isNull());
    }

    @Test
    void testUnsupportedFileType() throws Exception {
        MultipartFile mockFile = mock(MultipartFile.class);
        when(mockFile.getOriginalFilename()).thenReturn("program.exe");
        when(mockFile.getSize()).thenReturn(1024L);
        when(mockFile.isEmpty()).thenReturn(false);

        Result<?> result = kbController.upload(mockFile, 1L, null, false, requestWithUser(1L));

        assertFalse(result.isSuccess());
        assertEquals(400, result.getCode());
        assertTrue(result.getMessage().contains("不支持的文件格式"));
        verifyNoInteractions(ingestionService);
    }

    @Test
    void testDuplicateFileName() throws Exception {
        String fileName = "resume.md";
        MultipartFile mockFile = mock(MultipartFile.class);
        when(mockFile.getOriginalFilename()).thenReturn(fileName);
        when(mockFile.getSize()).thenReturn(1024L);
        when(mockFile.isEmpty()).thenReturn(false);

        when(documentRepository.countByUserIdAndStatusNot(anyLong(), any()))
            .thenReturn(5L);

        DocumentEntity existingDoc = DocumentEntity.builder()
            .id(1L)
            .userId(1L)
            .title("resume")
            .fileName("resume.md")
            .status(DocumentStatus.READY.getCode())
            .isDeleted(false)
            .build();

        when(documentRepository.findByUserIdAndTitle(anyLong(), eq("resume")))
            .thenReturn(Optional.of(existingDoc));

        Result<?> result = kbController.upload(mockFile, 1L, null, false, requestWithUser(1L));

        assertFalse(result.isSuccess());
        assertEquals(409, result.getCode());
        assertTrue(result.getMessage().contains("已存在同名文档"));
        verifyNoInteractions(ingestionService);
    }

    @Test
    void testMaxDocumentsLimit() throws Exception {
        String fileName = "note.md";
        MultipartFile mockFile = mock(MultipartFile.class);
        when(mockFile.getOriginalFilename()).thenReturn(fileName);
        when(mockFile.getSize()).thenReturn(1024L);
        when(mockFile.isEmpty()).thenReturn(false);

        when(documentRepository.countByUserIdAndStatusNot(anyLong(), any()))
            .thenReturn(20L);
        when(documentRepository.findByUserIdAndTitle(anyLong(), any()))
            .thenReturn(Optional.empty());

        Result<?> result = kbController.upload(mockFile, 1L, null, false, requestWithUser(1L));

        assertFalse(result.isSuccess());
        assertEquals(400, result.getCode());
        assertTrue(result.getMessage().contains("知识库已满"));
        verifyNoInteractions(ingestionService);
    }

    @Test
    void testEmptyFile() throws Exception {
        MultipartFile mockFile = mock(MultipartFile.class);
        when(mockFile.getOriginalFilename()).thenReturn("empty.txt");
        when(mockFile.isEmpty()).thenReturn(true);

        Result<?> result = kbController.upload(mockFile, 1L, null, false, requestWithUser(1L));

        assertFalse(result.isSuccess());
        assertEquals("文件为空", result.getMessage());
    }

    @Test
    void testUploadOverwriteDeletedDocument() throws Exception {
        String fileName = "old_note.md";
        MultipartFile mockFile = mock(MultipartFile.class);
        when(mockFile.getOriginalFilename()).thenReturn(fileName);
        when(mockFile.getSize()).thenReturn(1024L);
        when(mockFile.isEmpty()).thenReturn(false);
        when(mockFile.getInputStream())
            .thenReturn(new ByteArrayInputStream("# old note".getBytes()));

        when(documentRepository.countByUserIdAndStatusNot(anyLong(), any()))
            .thenReturn(5L);

        DocumentEntity deletedDoc = DocumentEntity.builder()
            .id(1L)
            .userId(1L)
            .title("old_note")
            .fileName("old_note.md")
            .status(DocumentStatus.FAILED.getCode())
            .isDeleted(true)
            .build();

        when(documentRepository.findByUserIdAndTitle(anyLong(), eq("old_note")))
            .thenReturn(Optional.of(deletedDoc));

        when(ingestionService.submit(eq(fileName), any(), eq(1L), isNull(), isNull()))
            .thenReturn(new IngestionTask.Accepted(1L, java.util.UUID.randomUUID(), 1, 0));

        Result<DocumentIngestService.IngestResult> result =
            kbController.upload(mockFile, 1L, null, false, requestWithUser(1L));

        assertTrue(result.isSuccess(), "code=" + result.getCode() + " msg=" + result.getMessage());
        assertEquals(1L, result.getData().documentId());
    }

    @Test
    void documentChunksReturnsAdaptiveMetadataAndDocWeight() {
        DocumentEntity doc = DocumentEntity.builder()
                .id(10L).userId(1L).title("架构笔记").fileName("arch.md")
                .tag("后端").docWeight(1.5).docType("MARKDOWN").isDeleted(false).build();
        when(documentRepository.findById(10L)).thenReturn(Optional.of(doc));
        when(chunkRepository.findByDocumentId(10L)).thenReturn(List.of(
                DocumentChunkEntity.builder()
                        .id(100L).documentId(10L).chunkIndex(0)
                        .content("【第一章 > 1.1】\n正文")
                        .chunkType("section").startOffset(12).endOffset(48)
                        .metadata("{\"section\":\"第一章 > 1.1\",\"level\":2}")
                        .build()
        ));

        Result<Map<String, Object>> res = kbController.documentChunks(10L, 1L, requestWithUser(1L));
        assertTrue(res.isSuccess());
        Map<String, Object> data = res.getData();
        assertEquals(1.5, data.get("docWeight"));
        assertEquals("MARKDOWN", data.get("docType"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> chunks = (List<Map<String, Object>>) data.get("chunks");
        assertEquals(1, chunks.size());
        assertEquals("section", chunks.get(0).get("chunkType"));
        assertEquals(12, chunks.get(0).get("startOffset"));
        assertEquals(48, chunks.get(0).get("endOffset"));
        assertTrue(String.valueOf(chunks.get(0).get("metadata")).contains("第一章 > 1.1"));
    }

    @Test
    void testRestoreDocumentWithoutChunksRebuildsFromPersistedSource() {
        DocumentEntity deletedDoc = DocumentEntity.builder()
            .id(12L)
            .userId(1L)
            .title("resume")
            .fileName("resume.pdf")
            .status(DocumentStatus.READY.getCode())
            .isDeleted(true)
            .build();
        when(documentRepository.findById(12L)).thenReturn(Optional.empty());
        when(documentRepository.findByIdIncludingDeleted(12L)).thenReturn(Optional.of(deletedDoc));
        when(chunkRepository.countByDocumentId(12L)).thenReturn(0L);
        when(ingestionService.restoreFromSourceIfAvailable(12L, 1L)).thenReturn(true);

        Result<Boolean> result = kbController.restore(12L, 1L, requestWithUser(1L));

        assertTrue(result.isSuccess());
        verify(documentRepository).findByIdIncludingDeleted(12L);
        verify(ingestionService).restoreFromSourceIfAvailable(12L, 1L);
    }

    @Test
    void testUpdateDocumentMetaTitleAndWeight() {
        DocumentEntity doc = DocumentEntity.builder()
            .id(15L)
            .userId(1L)
            .title("11.12简历")
            .tag("简历")
            .docWeight(1.0)
            .status(DocumentStatus.READY.getCode())
            .isDeleted(false)
            .build();
        when(documentRepository.findById(15L)).thenReturn(Optional.of(doc));
        when(documentRepository.updateMeta(15L, 1L, "秋招简历-后端", 1.8)).thenReturn(true);

        var body = java.util.Map.<String, Object>of("title", "秋招简历-后端", "docWeight", 1.8);
        var result = kbController.updateMeta(15L, 1L, body, requestWithUser(1L));

        assertTrue(result.isSuccess());
        assertEquals("秋招简历-后端", result.getData().get("title"));
        assertEquals(1.8, result.getData().get("docWeight"));
        verify(documentRepository).updateMeta(15L, 1L, "秋招简历-后端", 1.8);
    }

    @Test
    void testGetDocumentFullTextFallsBackToChunksWhenFullTextEmpty() {
        DocumentEntity doc = DocumentEntity.builder()
            .id(16L)
            .userId(1L)
            .title("notes")
            .fileName("notes.md")
            .tag("Java")
            .docWeight(1.5)
            .fullText(null)
            .isDeleted(false)
            .build();
        when(documentRepository.findById(16L)).thenReturn(Optional.of(doc));
        when(chunkRepository.findByDocumentId(16L)).thenReturn(java.util.List.of(
            cn.ray.application.kb.model.DocumentChunkEntity.builder().id(1L).chunkIndex(0).content("第一段").build(),
            cn.ray.application.kb.model.DocumentChunkEntity.builder().id(2L).chunkIndex(1).content("第二段").build()
        ));

        var result = kbController.documentFullText(16L, 1L, requestWithUser(1L));

        assertTrue(result.isSuccess());
        assertEquals("第一段\n\n第二段", result.getData().get("fullText"));
        assertEquals(8, result.getData().get("charCount"));
    }
}
