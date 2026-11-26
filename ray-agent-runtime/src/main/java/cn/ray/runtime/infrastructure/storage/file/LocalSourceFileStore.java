package cn.ray.runtime.infrastructure.storage.file;

import cn.ray.application.kb.ingestion.SourceFileStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.UUID;

/** UUID 文件名隔离用户原始文件名；容器部署时 root 必须挂载持久卷。 */
@Component
public class LocalSourceFileStore implements SourceFileStore {
    private final Path root;
    public LocalSourceFileStore(@Value("${kb.ingestion.storage-path:./data/kb-sources}") String path) {
        root = Path.of(path).toAbsolutePath().normalize();
    }

    @Override public String save(InputStream input) {
        String key = UUID.randomUUID().toString();
        Path temp = root.resolve(key + ".part");
        try {
            Files.createDirectories(root);
            try (OutputStream output = Files.newOutputStream(temp, StandardOpenOption.CREATE_NEW)) {
                input.transferTo(output);
            }
            try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.WRITE)) { channel.force(true); }
            try {
                Files.move(temp, resolve(key), StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temp, resolve(key));
            }
            return key;
        } catch (IOException failure) {
            try { Files.deleteIfExists(temp); } catch (IOException ignored) {}
            throw new UncheckedIOException("源文件持久化失败", failure);
        }
    }

    @Override public InputStream open(String key) {
        try { return Files.newInputStream(resolve(key)); }
        catch (IOException failure) { throw new UncheckedIOException("无法读取入库源文件", failure); }
    }

    @Override public void delete(String key) {
        if (key == null || key.isBlank()) return;
        try {
            Files.deleteIfExists(resolve(key));
        } catch (Exception ignored) {
        }
    }

    private Path resolve(String key) {
        if (key == null || !key.matches("[0-9a-fA-F-]{36}") || !UUID.fromString(key).toString().equalsIgnoreCase(key)) {
            throw new IllegalArgumentException("无效的源文件标识");
        }
        Path path = root.resolve(key).normalize();
        if (!path.getParent().equals(root)) throw new IllegalArgumentException("无效的源文件路径");
        return path;
    }
}
