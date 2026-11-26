package cn.ray.runtime.config.session;

import cn.ray.application.session.port.MessageRepository;
import cn.ray.application.session.port.SessionRepository;
import cn.ray.application.session.service.SessionService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 按功能装配依赖，运行状态仍由请求独立持有。 */
@Configuration

public class SessionConfig {
    @Bean
    public SessionService sessionService(SessionRepository sessionRepository,
                                         MessageRepository messageRepository) {
        return new SessionService(sessionRepository, messageRepository);
    }
}
