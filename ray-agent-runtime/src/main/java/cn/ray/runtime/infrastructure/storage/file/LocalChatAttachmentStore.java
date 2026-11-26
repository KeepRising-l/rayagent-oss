package cn.ray.runtime.infrastructure.storage.file;

import cn.ray.application.attachment.ChatAttachmentStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.nio.file.*;

/** 用户目录与随机ID隔离附件；文件名从不参与磁盘路径。 */
@Component
public class LocalChatAttachmentStore implements ChatAttachmentStore {
    private final Path root;
    private final ObjectMapper json = new ObjectMapper();
    public LocalChatAttachmentStore(@Value("${chat.attachments.directory:data/chat-attachments}") String directory) {
        root = Path.of(directory).toAbsolutePath().normalize();
    }
    private Path location(long userId, String id) {
        if (userId <= 0 || id == null || !id.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) {
            throw new IllegalArgumentException("附件不存在或无权访问");
        }
        return root.resolve(Long.toString(userId)).resolve(id);
    }
    private record Metadata(Info info, String text) {}
    @Override public void save(long userId, Stored attachment) {
        Path path = location(userId, attachment.info().id());
        try {
            Files.createDirectories(path.getParent());
            Files.write(path.resolveSibling(path.getFileName() + ".bin"), attachment.bytes(), StandardOpenOption.CREATE_NEW);
            Files.writeString(path.resolveSibling(path.getFileName() + ".json"), json.writeValueAsString(new Metadata(attachment.info(), attachment.text())), StandardOpenOption.CREATE_NEW);
        } catch (Exception e) { throw new IllegalStateException("保存聊天附件失败", e); }
    }
    @Override public Stored read(long userId, String id) {
        Path path = location(userId, id);
        try {
            Metadata metadata = json.readValue(Files.readString(path.resolveSibling(id + ".json")), Metadata.class);
            return new Stored(metadata.info(), Files.readAllBytes(path.resolveSibling(id + ".bin")), metadata.text());
        } catch (Exception e) { throw new IllegalArgumentException("附件不存在或无权访问，请重新上传"); }
    }
}
