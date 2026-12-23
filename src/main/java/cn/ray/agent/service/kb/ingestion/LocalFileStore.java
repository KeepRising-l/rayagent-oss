package cn.ray.agent.service.kb.ingestion;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.UUID;

/**
 * 知识库原始上传文件本地存储。
 * 为什么不把十几 MB 的二进制原文件塞进 RabbitMQ 消息或数据库？
 * MQ 单条大消息会严重阻塞 Broker 网络通道，先把文件落盘，数据库和 MQ 只传递轻量的 storageKey（文件名 UUID）。
 */
@Component
public class LocalFileStore {

    private final Path baseDir;

    public LocalFileStore(@Value("${kb.ingestion.storage-path:./data/kb-sources}") String storagePath) {
        this.baseDir = Path.of(storagePath).toAbsolutePath().normalize();
    }

    public String save(InputStream input) {
        try {
            Files.createDirectories(baseDir);
            String key = UUID.randomUUID() + ".bin";
            Path target = resolveSafePath(key);
            Files.copy(input, target, StandardCopyOption.REPLACE_EXISTING);
            return key;
        } catch (IOException e) {
            throw new IllegalStateException("保存上传源文件失败", e);
        }
    }

    public InputStream open(String storageKey) {
        try {
            return Files.newInputStream(resolveSafePath(storageKey));
        } catch (IOException e) {
            throw new IllegalStateException("读取上传源文件失败: " + storageKey, e);
        }
    }

    public void deleteQuietly(String storageKey) {
        if (storageKey == null || storageKey.isBlank()) {
            return;
        }
        try {
            Files.deleteIfExists(resolveSafePath(storageKey));
        } catch (Exception ignored) {
        }
    }

    private Path resolveSafePath(String storageKey) {
        if (storageKey == null || storageKey.contains("..") || storageKey.contains("/") || storageKey.contains("\\")) {
            throw new IllegalArgumentException("非法的存储键: " + storageKey);
        }
        Path resolved = baseDir.resolve(storageKey).normalize();
        if (!resolved.startsWith(baseDir)) {
            throw new IllegalArgumentException("越界的存储路径");
        }
        return resolved;
    }
}
