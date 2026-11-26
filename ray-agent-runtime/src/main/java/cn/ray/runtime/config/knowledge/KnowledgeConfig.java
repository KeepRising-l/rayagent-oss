package cn.ray.runtime.config.knowledge;

import cn.ray.application.kb.ingestion.IngestionTaskRepository;
import cn.ray.application.kb.model.DocumentChunkEntity;
import cn.ray.application.kb.model.DocumentEntity;
import cn.ray.application.kb.port.DocumentChunkRepository;
import cn.ray.application.kb.port.DocumentParserPort;
import cn.ray.application.kb.port.DocumentRepository;
import cn.ray.application.kb.port.EmbeddingPort;
import cn.ray.application.kb.port.KeywordIndexPort;
import cn.ray.application.kb.service.answer.KbChatService;
import cn.ray.application.kb.service.chunk.AdaptiveChunker;
import cn.ray.application.kb.service.chunk.TextChunker;
import cn.ray.application.kb.service.DocumentIngestService;
import cn.ray.application.kb.service.KnowledgeWriteService;
import cn.ray.application.kb.service.rag.ChunkReranker;
import cn.ray.application.kb.service.rag.QueryRewriteService;
import cn.ray.application.tag.DocumentTagRepository;
import cn.ray.application.tag.TagAliasRepository;
import cn.ray.application.tag.TagService;
import cn.ray.application.usage.service.UsageCollector;
import cn.ray.domain.agent.adapter.port.ModelPort;
import cn.ray.domain.agent.service.armory.AgentArmoryService;
import cn.ray.domain.agent.service.execution.AgentExecutionService;
import cn.ray.domain.knowledge.adapter.port.KeywordSearchPort;
import cn.ray.domain.knowledge.adapter.port.KnowledgeSearchPort;
import cn.ray.domain.knowledge.service.answer.KnowledgeAnswerService;
import cn.ray.domain.knowledge.service.rag.CitationAssembler;
import cn.ray.domain.knowledge.service.rag.HybridRetriever;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 按功能装配依赖，运行状态仍由请求独立持有。 */
@Configuration
public class KnowledgeConfig {
    @Bean
    public DocumentIngestService documentIngestService(DocumentParserPort documentParserPort, EmbeddingPort embeddingPort,
            DocumentRepository<DocumentEntity> documentRepository, DocumentChunkRepository<DocumentChunkEntity> chunkRepository,
            org.springframework.transaction.support.TransactionTemplate transactionTemplate,
            KeywordIndexPort keywordIndex) {
        return new DocumentIngestService(documentParserPort, embeddingPort,
                documentRepository, chunkRepository, new TextChunker(), new AdaptiveChunker(),
                transactionTemplate, keywordIndex);
    }

    @Bean
    public KnowledgeWriteService knowledgeWriteService(DocumentRepository<DocumentEntity> documentRepository,
            DocumentChunkRepository<DocumentChunkEntity> chunkRepository, EmbeddingPort embeddingPort,
            DocumentIngestService documentIngestService,
            org.springframework.transaction.support.TransactionTemplate transactions,
            KeywordIndexPort keywordIndex,
            IngestionTaskRepository tasks,
            @Value("${kb.max-documents-per-user:20}") int maxDocs) {
        KnowledgeWriteService s = new KnowledgeWriteService(documentIngestService, documentRepository,
                chunkRepository, embeddingPort, new TextChunker(), new AdaptiveChunker(),
                transactions, keywordIndex, tasks);
        s.setMaxDocumentsPerUser(maxDocs);
        return s;
    }

    @Bean
    public TagService tagService(TagAliasRepository tagAliasRepository,
                                 DocumentTagRepository documentTagRepository) {
        return new TagService(tagAliasRepository, documentTagRepository);
    }

    @Bean(destroyMethod = "close")
    public HybridRetriever hybridRetriever(KnowledgeSearchPort knowledgeSearchPort, KeywordSearchPort keywords) {
        return new HybridRetriever(knowledgeSearchPort, keywords);
    }

    @Bean
    public QueryRewriteService queryRewriteService(ModelPort modelPort,
                                                   @Value("${rag.rewrite.enabled:true}") boolean enabled,
                                                   @Value("${llm.model:}") String model) {
        return new QueryRewriteService(modelPort, enabled, model);
    }

    @Bean
    public KnowledgeAnswerService knowledgeAnswerService(ModelPort modelPort,
            @Value("${rag.search.candidate-k:12}") int ragCandidateK,
            @Value("${rag.search.top-k:5}") int ragTopK,
            @Value("${rag.search.min-score:0.45}") double ragMinScore,
            @Value("${agent.context-window-tokens:131072}") int contextWindowTokens,
            HybridRetriever retriever,
            ChunkReranker chunkReranker) {
        return new KnowledgeAnswerService(retriever, new CitationAssembler(), chunkReranker, modelPort,
                ragCandidateK, ragTopK, ragMinScore, contextWindowTokens);
    }

    @Bean
    public KbChatService kbChatService(@Value("${llm.model:}") String model,
                                       UsageCollector usageCollector,
                                       AgentArmoryService armory,
                                       AgentExecutionService executions,
                                       QueryRewriteService queryRewriteService) {
        return new KbChatService(armory, model, usageCollector, executions, queryRewriteService);
    }
}
