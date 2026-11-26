package cn.ray.runtime.config.session;

import cn.ray.application.attachment.ChatAttachmentService;
import cn.ray.application.attachment.ChatAttachmentStore;
import cn.ray.application.kb.port.DocumentParserPort;
import org.springframework.context.annotation.*;

@Configuration
public class ChatAttachmentConfig {
    @Bean public ChatAttachmentService chatAttachmentService(ChatAttachmentStore store, DocumentParserPort parser) {
        return new ChatAttachmentService(store, parser);
    }
}
