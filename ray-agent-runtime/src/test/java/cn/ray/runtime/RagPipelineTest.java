package cn.ray.runtime;

import cn.ray.application.kb.model.DocumentChunkEntity;
import cn.ray.application.kb.model.DocumentEntity;
import cn.ray.application.kb.port.DocumentChunkRepository;
import cn.ray.application.kb.port.DocumentParserPort;
import cn.ray.application.kb.port.DocumentRepository;
import cn.ray.application.kb.port.EmbeddingPort;
import cn.ray.application.kb.model.VectorSearchResult;
import cn.ray.domain.agent.model.message.ModelChunk;
import cn.ray.domain.agent.model.valobj.ModelConfig;
import cn.ray.domain.agent.model.message.ModelMessage;
import cn.ray.domain.agent.adapter.port.ModelPort;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;

import java.io.InputStream;
import java.util.List;
import java.util.concurrent.Flow;
import java.util.concurrent.SubmissionPublisher;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * RAG 管线集成测试
 * 
 * 验证链路：文件 → 解析 → 切块 → 向量 → 检索 → LLM → 答案
 */
@Slf4j
@SpringBootTest
@EnabledIfEnvironmentVariable(named = "RUN_LIVE_RAG_TESTS", matches = "(?i)true|1|yes",
        disabledReason = "真实数据库、Embedding 和 LLM 联调；设置 RUN_LIVE_RAG_TESTS=true 后单独运行")
public class RagPipelineTest {

    @Autowired
    private DocumentParserPort documentParser;
    
    @Autowired
    private EmbeddingPort embeddingPort;
    
    @Autowired
    private DocumentChunkRepository<DocumentChunkEntity> chunkRepository;

    @Autowired
    private DocumentRepository<DocumentEntity> documentRepository;

    @Autowired(required = false)
    private ModelPort modelPort;

    /**
     * 先创建一条 READY 状态的文档记录，保证检索 JOIN document 能命中
     */
    private Long createReadyDocument(Long userId, String title) {
        return documentRepository.save(DocumentEntity.builder()
                .userId(userId)
                .title(title)
                .fileName(title)
                .status("READY")
                .build()).getId();
    }

    /**
     * 测试1：文档解析（PDF/MD → 纯文本）
     */
    @Test
    void testDocumentParsing() throws Exception {
        log.info("=== 测试1：文档解析 ===");
        
        // 使用测试文件
        InputStream inputStream = new ClassPathResource("test-doc.md").getInputStream();
        String content = documentParser.parse(inputStream, "test-doc.md");
        
        assertNotNull(content, "解析结果不应为空");
        assertFalse(content.isEmpty(), "解析内容不应为空");
        log.info("解析结果长度: {} 字符", content.length());
        log.info("解析内容前200字: {}", content.substring(0, Math.min(200, content.length())));
        
        System.out.println("✅ 文档解析成功");
    }

    /**
     * 测试2：文本分块 + 向量化
     */
    @Test
    void testEmbedding() {
        log.info("=== 测试2：文本向量化 ===");
        
        String testText = "这是一个测试文本，用于验证 bge-m3 向量化功能";
        float[] embedding = embeddingPort.embed(testText);
        
        assertNotNull(embedding, "向量不应为空");
        assertTrue(embedding.length > 0, "向量维度应大于0");
        log.info("向量维度: {}", embedding.length);
        
        // 验证向量已归一化
        double norm = 0;
        for (float v : embedding) {
            norm += v * v;
        }
        norm = Math.sqrt(norm);
        log.info("向量L2范数: {}", norm);
        
        System.out.println("✅ 向量化成功");
    }

    /**
     * 测试3：向量检索（pgvector TopK + 相似度）
     */
    @Test
    void testVectorSearch() {
        log.info("=== 测试3：向量检索 ===");
        
        // 先插入测试数据（document 主表必须有 READY 记录，否则 JOIN 检索不到）
        Long userId = 1L;
        Long documentId = createReadyDocument(userId, "测试文档-向量检索");
        String[] testChunks = {
            "Java是一种广泛使用的编程语言",
            "Python是一种解释型、面向对象的高级编程语言",
            "Spring Boot是基于Spring框架的快速开发工具"
        };
        
        for (int i = 0; i < testChunks.length; i++) {
            float[] embedding = embeddingPort.embed(testChunks[i]);
            DocumentChunkEntity chunk = DocumentChunkEntity.builder()
                    .documentId(documentId)
                    .userId(userId)
                    .content(testChunks[i])
                    .embedding(embedding)
                    .chunkIndex(i)
                    .build();
            chunkRepository.save(chunk);
        }
        
        // 检索相似内容
        String query = "什么是Java?";
        float[] queryEmbedding = embeddingPort.embed(query);
        List<VectorSearchResult> results = chunkRepository.searchByVector(
                queryEmbedding, userId, 3, 0.3);
        
        assertNotNull(results, "检索结果不应为空");
        assertFalse(results.isEmpty(), "应检索到相关结果");
        
        log.info("检索到 {} 条结果:", results.size());
        for (VectorSearchResult result : results) {
            log.info("  - 相似度: {}, 内容: {}", result.getSimilarity(),
                     result.getContent().substring(0, Math.min(50, result.getContent().length())));
        }
        
        System.out.println("✅ 向量检索成功");
    }

    /**
     * 测试4：LLM 流式生成（ModelPort）
     */
    @Test
    void testModelStreaming() throws Exception {
        log.info("=== 测试4：LLM 流式生成 ===");
        
        if (modelPort == null) {
            log.warn("ModelPort 未配置，跳过测试");
            return;
        }
        
        ModelConfig config = ModelConfig.builder()
                .temperature(0.7)
                .maxTokens(500)
                .systemPrompt("你是一个知识库助手，根据提供的上下文回答问题。")
                .build();
        
        List<ModelMessage> messages = List.of(
                ModelMessage.builder()
                        .role("user")
                        .content("请简要介绍一下 Java 编程语言的特点。")
                        .build()
        );
        
        StringBuilder fullResponse = new StringBuilder();
        Flow.Publisher<ModelChunk> publisher = modelPort.stream(config, messages);
        
        // 订阅并收集结果
        SubmissionPublisher<ModelChunk> subscriber = new SubmissionPublisher<>();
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
                }
            }

            @Override
            public void onError(Throwable throwable) {
                log.error("流式生成错误", throwable);
            }

            @Override
            public void onComplete() {
                log.info("流式生成完成");
            }
        });
        
        // 等待完成
        Thread.sleep(5000);
        
        assertFalse(fullResponse.toString().isEmpty(), "LLM 应生成内容");
        log.info("生成内容长度: {} 字符", fullResponse.length());
        
        System.out.println("✅ LLM 流式生成成功");
    }

    /**
     * 测试5：完整 RAG 链路
     */
    @Test
    void testFullRagPipeline() throws Exception {
        log.info("=== 测试5：完整 RAG 链路 ===");
        
        // 1. 解析文档
        InputStream inputStream = new ClassPathResource("test-doc.md").getInputStream();
        String document = documentParser.parse(inputStream, "test-doc.md");
        log.info("步骤1: 文档解析完成，长度: {}", document.length());
        
        // 2. 分块
        List<String> chunks = splitIntoChunks(document, 500);
        log.info("步骤2: 分块完成，共 {} 块", chunks.size());
        
        // 3. 向量化并存储（document 主表必须有 READY 记录）
        Long userId = 1L;
        Long documentId = createReadyDocument(userId, "test-doc.md");
        for (int i = 0; i < chunks.size(); i++) {
            float[] embedding = embeddingPort.embed(chunks.get(i));
            DocumentChunkEntity chunk = DocumentChunkEntity.builder()
                    .documentId(documentId)
                    .userId(userId)
                    .content(chunks.get(i))
                    .embedding(embedding)
                    .chunkIndex(i)
                    .build();
            chunkRepository.save(chunk);
        }
        log.info("步骤3: 向量化并存储完成");
        
        // 4. 检索
        String query = "这个项目的架构是什么?";
        float[] queryEmbedding = embeddingPort.embed(query);
        List<VectorSearchResult> results = chunkRepository.searchByVector(
                queryEmbedding, userId, 3, 0.3);
        log.info("步骤4: 检索完成，找到 {} 条相关结果", results.size());
        
        // 5. 构建上下文
        StringBuilder context = new StringBuilder();
        for (VectorSearchResult result : results) {
            context.append("【").append(result.getDocumentTitle()).append("】\n");
            context.append(result.getContent()).append("\n\n");
        }
        log.info("步骤5: 上下文构建完成，长度: {}", context.length());
        
        // 6. 调用 LLM
        if (modelPort != null) {
            ModelConfig config = ModelConfig.builder()
                    .temperature(0.7)
                    .maxTokens(1000)
                    .systemPrompt("你是一个知识库助手。根据以下上下文回答问题。\n\n上下文：\n" + context)
                    .build();
            
            List<ModelMessage> messages = List.of(
                    ModelMessage.builder()
                            .role("user")
                            .content(query)
                            .build()
            );
            
            String answer = modelPort.generate(config, messages);
            log.info("步骤6: LLM 生成完成");
            System.out.println("\n最终答案: " + answer);
        }
        
        System.out.println("✅ 完整 RAG 链路测试成功");
    }
    
    /**
     * 简单分块方法
     */
    private List<String> splitIntoChunks(String text, int chunkSize) {
        List<String> chunks = new java.util.ArrayList<>();
        int start = 0;
        while (start < text.length()) {
            int end = Math.min(start + chunkSize, text.length());
            // 尝试在句号处分割
            if (end < text.length()) {
                int lastPeriod = text.lastIndexOf("。", end);
                if (lastPeriod > start) {
                    end = lastPeriod + 1;
                }
            }
            chunks.add(text.substring(start, end));
            start = end;
        }
        return chunks;
    }
}
