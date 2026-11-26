package cn.ray.runtime.infrastructure.storage.file;

import cn.ray.application.assistant.AssistantAvatarStore;
import cn.ray.application.assistant.AssistantProfileService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.*;
import java.util.UUID;

/** 头像统一解码为静态PNG，裁切缩放后保存；文件名不使用用户输入。 */
@Component
public class LocalAssistantAvatarStore implements AssistantAvatarStore {
    private final Path root;
    public LocalAssistantAvatarStore(@Value("${assistant.avatars.directory:data/assistant-avatars}") String directory) {
        root = Path.of(directory).toAbsolutePath().normalize();
    }
    private Path path(long userId, String id) {
        if (userId <= 0 || id == null || !id.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) {
            throw new IllegalArgumentException("头像不存在或无权访问");
        }
        return root.resolve(Long.toString(userId)).resolve(id + ".png");
    }
    @Override public String save(long userId, byte[] source) {
        if (source == null || source.length == 0 || source.length > AssistantProfileService.MAX_AVATAR_BYTES) {
            throw new IllegalArgumentException("请选择不超过5MB的头像图片");
        }
        byte[] normalized = normalize(source);
        String id = UUID.randomUUID().toString();
        Path target = path(userId, id);
        try {
            Files.createDirectories(target.getParent());
            Files.write(target, normalized, StandardOpenOption.CREATE_NEW);
            return id;
        } catch (IOException e) { throw new IllegalStateException("保存头像失败，请检查图片目录权限", e); }
    }
    private byte[] normalize(byte[] source) {
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(source))) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) throw new IllegalArgumentException("图片无法读取，请选择PNG、JPEG或GIF图片");
            var reader = readers.next();
            try {
                if (!java.util.Set.of("png", "jpeg", "jpg", "gif").contains(reader.getFormatName().toLowerCase(java.util.Locale.ROOT))) {
                    throw new IllegalArgumentException("请选择PNG、JPEG或GIF图片");
                }
                reader.setInput(input);
                int width = reader.getWidth(0), height = reader.getHeight(0);
                if (width < 1 || height < 1 || width > 8192 || height > 8192 || (long) width * height > 16_777_216L) {
                    throw new IllegalArgumentException("头像分辨率过大，请先缩小图片");
                }
                var image = reader.read(0);
                var square = new BufferedImage(512, 512, BufferedImage.TYPE_INT_ARGB);
                var graphics = square.createGraphics();
                try {
                    graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                    int side = Math.min(width, height), x = (width - side) / 2, y = (height - side) / 2;
                    graphics.drawImage(image, 0, 0, 512, 512, x, y, x + side, y + side, null);
                } finally { graphics.dispose(); }
                var output = new ByteArrayOutputStream();
                ImageIO.write(square, "png", output);
                return output.toByteArray();
            } finally { reader.dispose(); }
        } catch (IOException e) { throw new IllegalArgumentException("头像图片损坏，请重新选择", e); }
    }
    @Override public byte[] read(long userId, String id) {
        try { return Files.readAllBytes(path(userId, id)); }
        catch (IOException e) { throw new IllegalArgumentException("头像不存在或无权访问"); }
    }
    @Override public void delete(long userId, String id) {
        try { Files.deleteIfExists(path(userId, id)); }
        catch (IOException e) { throw new IllegalStateException("清理旧头像失败", e); }
    }
}
