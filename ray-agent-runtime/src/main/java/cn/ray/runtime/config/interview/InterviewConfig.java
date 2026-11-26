package cn.ray.runtime.config.interview;

import cn.ray.application.interview.port.InterviewRepository;
import cn.ray.application.interview.service.InterviewService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 按功能装配依赖，运行状态仍由请求独立持有。 */
@Configuration

public class InterviewConfig {
    @Bean
    public InterviewService interviewService(InterviewRepository interviewRepository) {
        return new InterviewService(interviewRepository);
    }
}
