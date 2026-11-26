package cn.ray.runtime.config.executor;

import cn.ray.domain.agent.service.react.ScalingThreadPoolExecutor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 按功能装配依赖，运行状态仍由请求独立持有。 */
@Configuration

public class ChatExecutorConfig {
    @Bean(destroyMethod = "shutdown")
    @org.springframework.context.annotation.Primary
    public java.util.concurrent.ExecutorService chatExecutor() {
        return new ScalingThreadPoolExecutor(8, 32, 60L, java.util.concurrent.TimeUnit.SECONDS,
                32, task -> {
                    Thread thread = new Thread(task, "chat-execution");
                    thread.setDaemon(true);
                    return thread;
                }, new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());
    }
}
