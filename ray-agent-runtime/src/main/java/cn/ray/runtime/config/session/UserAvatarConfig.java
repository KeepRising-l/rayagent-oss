package cn.ray.runtime.config.session;

import cn.ray.application.identity.port.UserRepository;
import cn.ray.application.identity.service.UserAvatarService;
import cn.ray.runtime.infrastructure.storage.file.LocalAssistantAvatarStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.*;

@Configuration
public class UserAvatarConfig {
    @Bean public UserAvatarService userAvatarService(UserRepository users,
            @Value("${account.avatars.directory:data/user-avatars}") String directory) {
        return new UserAvatarService(users, new LocalAssistantAvatarStore(directory));
    }
}
