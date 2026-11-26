-- 启用 pgvector 扩展
CREATE EXTENSION IF NOT EXISTS vector;

-- 文档表
CREATE TABLE IF NOT EXISTS document (
    id BIGSERIAL PRIMARY KEY,
    user_id BIGINT NOT NULL,
    title VARCHAR(500) NOT NULL,
    file_name VARCHAR(255),
    storage_key VARCHAR(500),
    -- 用户自定义标签（领域）；F-53 标题与标签分离；空则默认取文件名
    tag VARCHAR(50),
    status VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    processing_started_at TIMESTAMP,
    processing_finished_at TIMESTAMP,
    error_message VARCHAR(500),
    is_deleted BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- 标签别名组（F-53 别名合并）：同 group_name 下的 tag_name 视为同一作用域
-- 已有库补列（CREATE TABLE IF NOT EXISTS 不会加新列）
ALTER TABLE document ADD COLUMN IF NOT EXISTS tag VARCHAR(50);
ALTER TABLE document ADD COLUMN IF NOT EXISTS processing_started_at TIMESTAMP;
ALTER TABLE document ADD COLUMN IF NOT EXISTS processing_finished_at TIMESTAMP;
ALTER TABLE document ADD COLUMN IF NOT EXISTS error_message VARCHAR(500);
ALTER TABLE document ADD COLUMN IF NOT EXISTS ingest_version BIGINT NOT NULL DEFAULT 0;

-- 持久入库任务同时作为 outbox；状态和租约令牌防止重复消息/旧消费者重复提交。
CREATE TABLE IF NOT EXISTS document_ingestion_task (
    id UUID PRIMARY KEY,
    document_id BIGINT NOT NULL REFERENCES document(id),
    user_id BIGINT NOT NULL,
    document_version BIGINT NOT NULL,
    storage_key VARCHAR(100) NOT NULL,
    file_name VARCHAR(255) NOT NULL,
    tag VARCHAR(50),
    status VARCHAR(20) NOT NULL DEFAULT 'PENDING'
        CHECK (status IN ('PENDING', 'PUBLISHED', 'PROCESSING', 'SUCCEEDED', 'FAILED', 'CANCELLED')),
    attempts INT NOT NULL DEFAULT 0,
    publish_attempts INT NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    published_at TIMESTAMPTZ,
    lease_token UUID,
    lease_until TIMESTAMPTZ,
    error_message VARCHAR(500),
    finished_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (document_id, document_version)
);
CREATE INDEX IF NOT EXISTS idx_ingest_dispatch ON document_ingestion_task(status, next_attempt_at);
CREATE INDEX IF NOT EXISTS idx_ingest_lease ON document_ingestion_task(lease_until) WHERE status = 'PROCESSING';
CREATE INDEX IF NOT EXISTS idx_ingest_user_doc ON document_ingestion_task(user_id, document_id, document_version DESC);

-- RAG V2 分层存储：完整文本 + 统计 + 权重 + 文档类型
ALTER TABLE document ADD COLUMN IF NOT EXISTS full_text TEXT;
ALTER TABLE document ADD COLUMN IF NOT EXISTS word_count INT DEFAULT 0;
ALTER TABLE document ADD COLUMN IF NOT EXISTS char_count INT DEFAULT 0;
ALTER TABLE document ADD COLUMN IF NOT EXISTS doc_weight DECIMAL(3,2) DEFAULT 1.0;
ALTER TABLE document ADD COLUMN IF NOT EXISTS doc_type VARCHAR(20) DEFAULT 'PLAIN_TEXT';

CREATE TABLE IF NOT EXISTS tag_alias (
    id BIGSERIAL PRIMARY KEY,
    user_id BIGINT NOT NULL,
    group_name VARCHAR(50) NOT NULL,
    tag_name VARCHAR(50) NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (user_id, tag_name)
);
CREATE INDEX IF NOT EXISTS idx_tag_alias_user ON tag_alias(user_id);

-- 文档分块表（含向量）
CREATE TABLE IF NOT EXISTS document_chunk (
    id BIGSERIAL PRIMARY KEY,
    document_id BIGINT NOT NULL REFERENCES document(id),
    user_id BIGINT NOT NULL,
    content TEXT NOT NULL,
    embedding vector(1024),
    chunk_index INT NOT NULL DEFAULT 0,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- 创建向量索引
DROP INDEX IF EXISTS idx_chunk_embedding;
CREATE INDEX IF NOT EXISTS idx_chunk_embedding_hnsw ON document_chunk USING hnsw (embedding vector_cosine_ops);
CREATE INDEX IF NOT EXISTS idx_chunk_user_id ON document_chunk(user_id);
CREATE INDEX IF NOT EXISTS idx_chunk_document_id ON document_chunk(document_id);
CREATE INDEX IF NOT EXISTS idx_document_user_id ON document(user_id);

-- RAG V2 分块位置与元数据：供引用卡片精确跳转 + 自适应分块保留章节结构
ALTER TABLE document_chunk ADD COLUMN IF NOT EXISTS start_offset INT DEFAULT 0;
ALTER TABLE document_chunk ADD COLUMN IF NOT EXISTS end_offset INT DEFAULT 0;
ALTER TABLE document_chunk ADD COLUMN IF NOT EXISTS chunk_type VARCHAR(20) DEFAULT 'paragraph';
ALTER TABLE document_chunk ADD COLUMN IF NOT EXISTS metadata JSONB;

-- BM25 倒排索引（混合检索的关键词一路）
CREATE TABLE IF NOT EXISTS bm25_index (
    id BIGSERIAL PRIMARY KEY,
    chunk_id BIGINT NOT NULL REFERENCES document_chunk(id) ON DELETE CASCADE,
    user_id BIGINT NOT NULL,
    term VARCHAR(100) NOT NULL,  -- 分词后的词项
    tf INT NOT NULL,             -- 词频
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_bm25_lookup ON bm25_index(user_id, term, tf DESC);
CREATE INDEX IF NOT EXISTS idx_bm25_chunk ON bm25_index(chunk_id);

-- BM25 文档统计（用于 IDF 计算）
CREATE TABLE IF NOT EXISTS document_stats (
    user_id BIGINT NOT NULL,
    term VARCHAR(100) NOT NULL,
    doc_count INT NOT NULL,  -- 包含该词的文档数
    total_docs INT NOT NULL, -- 用户的总文档数
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (user_id, term)
);
CREATE INDEX IF NOT EXISTS idx_doc_stats_user ON document_stats(user_id);

-- 系统用户表
CREATE TABLE IF NOT EXISTS sys_user (
    id BIGSERIAL PRIMARY KEY,
    username VARCHAR(50) NOT NULL UNIQUE,
    email VARCHAR(100) NOT NULL UNIQUE,
    password_hash VARCHAR(255) NOT NULL,
    status VARCHAR(20) NOT NULL DEFAULT 'ACTIVE',  -- ACTIVE, DISABLED
    role VARCHAR(20) NOT NULL DEFAULT 'USER',      -- USER, ADMIN
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    last_login_at TIMESTAMP,
    nickname VARCHAR(40),
    avatar VARCHAR(64)
);

-- 用户自带 LLM 配置（BYOK：用户在设置页填自己的对话模型 url/key/模型名；
-- 空表示用系统默认。embedding/tavily 不在 BYOK 范围内）
ALTER TABLE sys_user ADD COLUMN IF NOT EXISTS llm_base_url VARCHAR(500);
ALTER TABLE sys_user ADD COLUMN IF NOT EXISTS llm_api_key VARCHAR(500);
ALTER TABLE sys_user ADD COLUMN IF NOT EXISTS llm_model VARCHAR(100);

-- 用户资料字段（历史库增量升级：IF NOT EXISTS 保证重复执行安全）
ALTER TABLE sys_user ADD COLUMN IF NOT EXISTS nickname VARCHAR(40);
ALTER TABLE sys_user ADD COLUMN IF NOT EXISTS avatar VARCHAR(64);
ALTER TABLE sys_user ALTER COLUMN avatar TYPE VARCHAR(64);
ALTER TABLE sys_user ADD COLUMN IF NOT EXISTS assistant_name VARCHAR(120) NOT NULL DEFAULT 'RayAgent';
ALTER TABLE sys_user ADD COLUMN IF NOT EXISTS assistant_avatar VARCHAR(36);

-- 邮箱验证码表
CREATE TABLE IF NOT EXISTS sys_email_code (
    id BIGSERIAL PRIMARY KEY,
    email VARCHAR(100) NOT NULL,
    code VARCHAR(10) NOT NULL,
    used BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    expired_at TIMESTAMP NOT NULL
);

-- 验证码用途（REGISTER 注册 / RESET 重置密码）：防止两类验证码互相顶替
-- CREATE TABLE IF NOT EXISTS 不会给旧库加列，故显式补列
ALTER TABLE sys_email_code ADD COLUMN IF NOT EXISTS purpose VARCHAR(20) NOT NULL DEFAULT 'REGISTER';
CREATE INDEX IF NOT EXISTS idx_email_code_lookup ON sys_email_code(email, purpose, used, expired_at);

-- 公告表
CREATE TABLE IF NOT EXISTS sys_announcement (
    id BIGSERIAL PRIMARY KEY,
    title VARCHAR(200) NOT NULL,
    content TEXT NOT NULL,
    publisher_id BIGINT,
    status VARCHAR(20) NOT NULL DEFAULT 'DRAFT',  -- DRAFT, PUBLISHED
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- 公告查看记录（用于未读红点）
CREATE TABLE IF NOT EXISTS sys_announcement_view (
    id BIGSERIAL PRIMARY KEY,
    user_id BIGINT NOT NULL,
    announcement_id BIGINT NOT NULL,
    viewed_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (user_id, announcement_id)
);

-- 会话表（REQ-V2：一次提问交互的容器；带模式 + 检索作用域）
CREATE TABLE IF NOT EXISTS chat_session (
    id BIGSERIAL PRIMARY KEY,
    user_id BIGINT NOT NULL,
    -- 模式：KB / AGENT（与前端模式对齐；模拟面试已并入 KB + 单文档作用域）
    mode VARCHAR(20) NOT NULL,
    -- 会话标题（默认取首问前 30 字，可后续改）
    title VARCHAR(200) NOT NULL DEFAULT '新会话',
    -- 检索作用域：'ALL' = 全库；标签名；'document:{id}' = 单篇文档（面试/精读）
    scope_tag VARCHAR(50),
    -- ACTIVE 使用中 / ARCHIVED 已归档 / DELETED 已删除（软删）
    status VARCHAR(20) NOT NULL DEFAULT 'ACTIVE',
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
-- 应用场景：chat（普通问答）/ interview（模拟面试）/ deep_read（精读单篇）
-- 与 mode 正交：面试是 KB 模式下的一个场景，而不是独立模式
ALTER TABLE chat_session ADD COLUMN IF NOT EXISTS application_type VARCHAR(20) DEFAULT 'chat';

CREATE INDEX IF NOT EXISTS idx_chat_session_user ON chat_session(user_id, status, updated_at DESC);
CREATE INDEX IF NOT EXISTS idx_session_mode_type ON chat_session(user_id, mode, application_type, updated_at DESC);

-- 消息表（会话内一问一答及过程记录）
CREATE TABLE IF NOT EXISTS chat_message (
    id BIGSERIAL PRIMARY KEY,
    session_id BIGINT NOT NULL REFERENCES chat_session(id),
    user_id BIGINT NOT NULL,
    -- USER / ASSISTANT
    role VARCHAR(20) NOT NULL,
    content TEXT NOT NULL,
    -- CANCELLED = 半截回答（F-37）；DONE = 完整
    status VARCHAR(20) NOT NULL DEFAULT 'DONE',
    -- 引用 JSON（KB 卡片 / 网络 URL 列表），可空
    citations JSONB,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_chat_message_session ON chat_message(session_id, id);
ALTER TABLE chat_message ADD COLUMN IF NOT EXISTS attachments JSONB;
-- 回答与来源/主题快照在同一次 INSERT 中写入，旧消息保持 NULL。
ALTER TABLE chat_message ADD COLUMN IF NOT EXISTS conversation_state JSONB;

-- Token 用量记录（旁路采集，与会话删除解耦）
CREATE TABLE IF NOT EXISTS usage_record (
    id BIGSERIAL PRIMARY KEY,
    user_id BIGINT NOT NULL,
    session_id BIGINT,
    -- KB / AGENT / INTERVIEW
    mode VARCHAR(20),
    prompt_tokens INT NOT NULL DEFAULT 0,
    completion_tokens INT NOT NULL DEFAULT 0,
    total_tokens INT NOT NULL DEFAULT 0,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_usage_user_time ON usage_record(user_id, created_at);
CREATE INDEX IF NOT EXISTS idx_usage_time ON usage_record(created_at);

-- 模拟面试（F-27 报告留存；与会话关联）
CREATE TABLE IF NOT EXISTS interview (
    id BIGSERIAL PRIMARY KEY,
    user_id BIGINT NOT NULL,
    session_id BIGINT,
    document_id BIGINT,
    document_title VARCHAR(255),
    -- IN_PROGRESS / COMPLETED / FAILED
    status VARCHAR(20) NOT NULL DEFAULT 'IN_PROGRESS',
    report TEXT,
    report_status VARCHAR(20) DEFAULT 'NONE',
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    finished_at TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_interview_user ON interview(user_id, created_at DESC);

-- 用户建议 / BUG 反馈（右上角铃铛「提交建议」Tab）
CREATE TABLE IF NOT EXISTS sys_feedback (
    id BIGSERIAL PRIMARY KEY,
    user_id BIGINT NOT NULL,
    -- SUGGESTION 功能建议 / BUG 缺陷反馈
    type VARCHAR(20) NOT NULL DEFAULT 'SUGGESTION',
    content TEXT NOT NULL,
    -- NEW 待处理 / DONE 已处理（本期只负责写入，后台流转不在范围内）
    status VARCHAR(20) NOT NULL DEFAULT 'NEW',
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_feedback_user ON sys_feedback(user_id, created_at DESC);
ALTER TABLE sys_feedback ADD COLUMN IF NOT EXISTS admin_reply TEXT;
ALTER TABLE sys_feedback ADD COLUMN IF NOT EXISTS replied_at TIMESTAMP;

-- 登录令牌（持久化，重启不掉线）：只存令牌的 SHA-256 哈希，库泄露拿不到可用令牌
CREATE TABLE IF NOT EXISTS login_token (
    token_hash VARCHAR(64) PRIMARY KEY,
    user_id BIGINT NOT NULL,
    expires_at TIMESTAMP NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_login_token_user ON login_token(user_id);
CREATE INDEX IF NOT EXISTS idx_login_token_expires ON login_token(expires_at);

-- Agent 长期记忆：主数据按用户隔离，Markdown 通过接口生成。
CREATE TABLE IF NOT EXISTS agent_memory (
    id BIGSERIAL PRIMARY KEY,
    user_id BIGINT NOT NULL REFERENCES sys_user(id),
    content TEXT NOT NULL,
    content_hash VARCHAR(64) NOT NULL,
    embedding VECTOR(1024),
    source_session_id BIGINT REFERENCES chat_session(id),
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE(user_id, content_hash)
);
CREATE INDEX IF NOT EXISTS idx_agent_memory_user ON agent_memory(user_id, updated_at DESC);
CREATE INDEX IF NOT EXISTS idx_agent_memory_embedding_hnsw ON agent_memory USING hnsw (embedding vector_cosine_ops);

-- 原始消息不修改；摘要覆盖位置单调递增。
CREATE TABLE IF NOT EXISTS agent_context_summary (
    user_id BIGINT NOT NULL REFERENCES sys_user(id),
    session_id BIGINT NOT NULL REFERENCES chat_session(id),
    covered_message_id BIGINT NOT NULL,
    content TEXT NOT NULL,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY(user_id, session_id)
);

-- 向量模型标识（VectorStoreAdapter 写入时记录分块来源模型）
ALTER TABLE document_chunk ADD COLUMN IF NOT EXISTS embedding_model VARCHAR(250);

-- 系统运行时动态配置（管理端可在线覆盖搜索 / 向量 / 默认模型密钥及工具开关）
CREATE TABLE IF NOT EXISTS sys_config (
    config_key VARCHAR(100) PRIMARY KEY,
    config_value TEXT,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
