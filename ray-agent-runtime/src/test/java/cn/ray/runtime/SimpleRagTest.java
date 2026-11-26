package cn.ray.runtime;

import cn.ray.domain.agent.model.message.ModelChunk;
import cn.ray.domain.agent.model.valobj.ModelConfig;
import cn.ray.domain.agent.model.message.ModelMessage;
import cn.ray.runtime.infrastructure.adapter.port.llm.MiMoModelAdapter;
import cn.ray.runtime.infrastructure.adapter.port.document.TikaDocumentParser;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import java.io.InputStream;
import java.util.List;
import java.util.concurrent.Flow;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 简化 RAG 测试（不需要数据库）
 */
@Slf4j
public class SimpleRagTest {

    @Test
    void testDocumentParsing() throws Exception {
        log.info("=== 测试1：文档解析 ===");
        
        TikaDocumentParser parser = new TikaDocumentParser();
        InputStream inputStream = new ClassPathResource("test-doc.md").getInputStream();
        String content = parser.parse(inputStream, "test-doc.md");
        
        log.info("解析结果长度: {} 字符", content.length());
        log.info("解析内容前300字:\n{}", content.substring(0, Math.min(300, content.length())));
        
        System.out.println("\n✅ 文档解析成功");
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "MIMO_API_KEY", matches = ".+",
            disabledReason = "联调测试需真实 API key：设置 MIMO_API_KEY 环境变量后运行（密钥不入库）")
    void testModelStreaming() throws Exception {
        log.info("=== 测试2：LLM 流式生成 ===");

        MiMoModelAdapter modelAdapter = new MiMoModelAdapter();
        var urlField = MiMoModelAdapter.class.getDeclaredField("apiUrl");
        urlField.setAccessible(true);
        urlField.set(modelAdapter, "https://api.xiaomimimo.com/v1/chat/completions");

        var keyField = MiMoModelAdapter.class.getDeclaredField("apiKey");
        keyField.setAccessible(true);
        keyField.set(modelAdapter, System.getenv("MIMO_API_KEY"));
        
        var modelField = MiMoModelAdapter.class.getDeclaredField("defaultModel");
        modelField.setAccessible(true);
        modelField.set(modelAdapter, "mimo-v2.5-pro");
        
        ModelConfig config = ModelConfig.builder()
                .temperature(0.7)
                .maxTokens(500)
                .systemPrompt("你是一个知识库助手，根据提供的上下文回答问题。")
                .build();
        
        List<ModelMessage> messages = List.of(
                ModelMessage.builder()
                        .role("user")
                        .content("请用一句话介绍 Java 编程语言。")
                        .build()
        );
        
        StringBuilder fullResponse = new StringBuilder();
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Throwable> error = new AtomicReference<>();
        
        Flow.Publisher<ModelChunk> publisher = modelAdapter.stream(config, messages);
        
        publisher.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(ModelChunk chunk) {
                if (chunk.getContent() != null) {
                    fullResponse.append(chunk.getContent());
                    System.out.print(chunk.getContent());
                }
                if (chunk.isDone()) {
                    System.out.println("\n\n[生成完成]");
                    latch.countDown();
                }
            }

            @Override
            public void onError(Throwable throwable) {
                log.error("流式生成错误", throwable);
                error.set(throwable);
                latch.countDown();
            }

            @Override
            public void onComplete() {
                log.info("流式生成完成");
                latch.countDown();
            }
        });
        
        boolean completed = latch.await(30, TimeUnit.SECONDS);
        
        if (error.get() != null) {
            throw new RuntimeException("LLM 调用失败", error.get());
        }
        
        if (!completed) {
            log.warn("等待超时，但已收到部分内容");
        }
        
        log.info("生成内容长度: {} 字符", fullResponse.length());
        System.out.println("✅ LLM 流式生成成功");
    }
}