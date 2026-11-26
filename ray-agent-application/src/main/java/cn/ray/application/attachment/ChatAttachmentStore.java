package cn.ray.application.attachment;

/** 私有聊天附件存储；身份始终由入口令牌确定。 */
public interface ChatAttachmentStore {
    record Info(String id, String name, String mediaType, long size) {
        public boolean image() { return mediaType != null && mediaType.startsWith("image/"); }
    }
    record Stored(Info info, byte[] bytes, String text) {}
    void save(long userId, Stored attachment);
    Stored read(long userId, String id);
}
