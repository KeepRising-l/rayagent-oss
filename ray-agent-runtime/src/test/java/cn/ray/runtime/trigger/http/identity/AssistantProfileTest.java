package cn.ray.runtime.trigger.http.identity;

import cn.ray.application.assistant.*;
import cn.ray.runtime.infrastructure.storage.file.LocalAssistantAvatarStore;
import cn.ray.runtime.trigger.http.common.GlobalExceptionHandler;
import cn.ray.runtime.trigger.http.common.auth.AuthAttributes;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.Path;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class AssistantProfileTest {
    @TempDir Path root;
    static class Profiles implements AssistantProfileRepository {
        final Map<Long, AssistantProfile> values = new HashMap<>();
        public AssistantProfile find(long userId) { return values.getOrDefault(userId, AssistantProfile.defaults()); }
        public void saveName(long userId, String name) { values.put(userId, new AssistantProfile(name, find(userId).avatarId())); }
        public void saveAvatar(long userId, String id) { values.put(userId, new AssistantProfile(find(userId).name(), id)); }
    }
    private byte[] image(int width, int height) throws Exception {
        var source = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        var output = new ByteArrayOutputStream();
        ImageIO.write(source, "png", output);
        return output.toByteArray();
    }
    @Test void realHttpUploadNormalizesImageRestoresOnDiskAndIsolatesAccounts() throws Exception {
        var repository = new Profiles();
        var store = new LocalAssistantAvatarStore(root.toString());
        var service = new AssistantProfileService(repository, store);
        var mvc = MockMvcBuilders.standaloneSetup(new AssistantProfileController(service))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        mvc.perform(put("/api/account/assistant").requestAttr(AuthAttributes.AUTH_USER_ID, 1L)
                .contentType("application/json").content("{\"name\":\"小满\"}"))
                .andExpect(jsonPath("$.data.name").value("小满"));
        String uploaded = mvc.perform(multipart("/api/account/assistant/avatar")
                .file(new MockMultipartFile("file", "头像.png", "image/png", image(1000, 700)))
                .requestAttr(AuthAttributes.AUTH_USER_ID, 1L)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String id = new ObjectMapper().readTree(uploaded).path("data").path("avatarId").asText();
        assertFalse(id.isEmpty());
        byte[] result = mvc.perform(get("/api/account/assistant/avatar/" + id).requestAttr(AuthAttributes.AUTH_USER_ID, 1L))
                .andExpect(content().contentType("image/png")).andReturn().getResponse().getContentAsByteArray();
        var normalized = ImageIO.read(new ByteArrayInputStream(result));
        assertEquals(512, normalized.getWidth());
        assertEquals(512, normalized.getHeight());
        assertArrayEquals(result, new LocalAssistantAvatarStore(root.toString()).read(1, id));
        mvc.perform(get("/api/account/assistant/avatar/" + id).requestAttr(AuthAttributes.AUTH_USER_ID, 2L))
                .andExpect(jsonPath("$.code").value(400));
        assertEquals(AssistantProfile.defaults(), service.get(2));
        String previous = service.get(1).avatarId();
        String updated = service.upload(1, image(20, 30)).avatarId();
        assertNotEquals(previous, updated);
        assertThrows(IllegalArgumentException.class, () -> store.read(1, previous));
        service.resetAvatar(1);
        assertEquals(new AssistantProfile("小满", null), service.get(1));
        assertThrows(IllegalArgumentException.class, () -> store.read(1, updated));
    }
    @Test void invalidNamesImagesSizeAndPathsAreRejected() throws Exception {
        var service = new AssistantProfileService(new Profiles(), new LocalAssistantAvatarStore(root.toString()));
        for (String name : List.of("", "\n", "a\nb", "<script>", "a".repeat(31))) {
            assertThrows(IllegalArgumentException.class, () -> service.rename(1, name));
        }
        assertEquals("新名字", service.rename(1, " 新名字 ").name());
        assertThrows(IllegalArgumentException.class, () -> service.upload(1, "not image".getBytes()));
        assertThrows(IllegalArgumentException.class, () -> service.upload(1, new byte[AssistantProfileService.MAX_AVATAR_BYTES + 1]));
        assertThrows(IllegalArgumentException.class, () -> service.avatar(1, "../../other"));
        assertThrows(IllegalArgumentException.class, () -> service.upload(1, image(8193, 1)));
    }
    @Test void failedProfileUpdateRemovesNewlyStoredImage() throws Exception {
        var repository = mock(AssistantProfileRepository.class);
        when(repository.find(1)).thenReturn(AssistantProfile.defaults());
        doThrow(new IllegalStateException("database unavailable")).when(repository).saveAvatar(eq(1L), anyString());
        var storage = spy(new LocalAssistantAvatarStore(root.toString()));
        var service = new AssistantProfileService(repository, storage);
        assertThrows(IllegalStateException.class, () -> service.upload(1, image(10, 10)));
        verify(storage).delete(eq(1L), anyString());
    }
}
