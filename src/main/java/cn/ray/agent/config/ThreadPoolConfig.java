package cn.ray.agent.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 全局标准线程池配置（彻底替代原先散落各处的 6 个自定义静态池与魔改扩容队列）。
 *
 * 为什么要拆成两个独立线程池？
 * 1. chatExecutor 跑整轮 SSE 流式对话（耗时长达数秒至数十秒），如果和检索共用一个池，
 *    一旦并发提问占满线程，连对话内部发起的 RAG 双路检索子任务都会排队饿死（父子任务线程饥饿死锁）。
 * 2. 使用 Spring 标准 ThreadPoolTaskExecutor，随容器优雅停机，队列有界防 OOM。
 */
@Configuration
public class ThreadPoolConfig {

    /**
     * 处理 /api/chat/stream 的异步工作线程池：
     * 释放 Tomcat 请求线程（Servlet 线程一返回 SseEmitter 就可去接下一个请求），
     * 满载时采用 AbortPolicy 快速向客户端返回明确繁忙提示，而不是卡死 Tomcat 线程。
     */
    @Bean("chatExecutor")
    public Executor chatExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(8);
        executor.setMaxPoolSize(32);
        executor.setQueueCapacity(64);
        executor.setKeepAliveSeconds(60);
        executor.setThreadNamePrefix("chat-worker-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.initialize();
        return executor;
    }

    /**
     * 处理 RAG 双路检索（向量召回 + BM25 关键词召回）并行查询的专用线程池：
     * 满载时采用 CallerRunsPolicy 退回调用线程串行查，宁可变慢也不让检索报错中断回答。
     */
    @Bean("ragRecallExecutor")
    public Executor ragRecallExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(16);
        executor.setQueueCapacity(64);
        executor.setKeepAliveSeconds(60);
        executor.setThreadNamePrefix("rag-recall-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.initialize();
        return executor;
    }

    /**
     * SSE 注释心跳调度包装类（不直接暴露 ScheduledExecutorService Bean，防止 Spring @EnableScheduling 自动接管该池）。
     */
    @Bean("sseHeartbeatExecutor")
    public SseHeartbeatExecutor sseHeartbeatExecutor() {
        return new SseHeartbeatExecutor();
    }

    public static final class SseHeartbeatExecutor implements AutoCloseable {
        private final ScheduledExecutorService delegate;

        public SseHeartbeatExecutor() {
            AtomicInteger idx = new AtomicInteger(1);
            this.delegate = Executors.newScheduledThreadPool(2, runnable -> {
                Thread thread = new Thread(runnable, "sse-heartbeat-" + idx.getAndIncrement());
                thread.setDaemon(true);
                return thread;
            });
        }

        public ScheduledFuture<?> scheduleAtFixedRate(Runnable command, long initialDelay, long period, TimeUnit unit) {
            return delegate.scheduleAtFixedRate(command, initialDelay, period, unit);
        }

        @Override
        public void close() {
            delegate.shutdownNow();
        }
    }
}
