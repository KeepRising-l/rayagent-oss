package cn.ray.runtime.config.usage;

import cn.ray.application.usage.port.UsageRepository;
import cn.ray.application.usage.service.UsageCollector;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 按功能装配依赖，运行状态仍由请求独立持有。 */
@Configuration

public class UsageConfig {
    @Bean
    public UsageCollector usageCollector(UsageRepository usageRepository) {
        return new UsageCollector(usageRepository);
    }
}
