package cn.ray.runtime.config.session;

import cn.ray.application.assistant.*;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class AssistantProfileConfig {
    @Bean public AssistantProfileService assistantProfileService(AssistantProfileRepository profiles, AssistantAvatarStore avatars) {
        return new AssistantProfileService(profiles, avatars);
    }
}
