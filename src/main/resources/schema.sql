-- 启用 pgvector 扩展（存储 1024 维文本向量并支持 HNSW 余弦近似检索）
CREATE EXTENSION IF NOT EXISTS vector;

-- 1. 极简用户表（去掉花哨头像、人设、BYOK 加密列）
CREATE TABLE IF NOT EXISTS sys_user (
    id BIGSERIAL PRIMARY KEY,
    username VARCHAR(50) NOT NULL UNIQUE,
    email VARCHAR(100) UNIQUE,
    password_hash VARCHAR(255) NOT NULL,
    status VARCHAR(20) NOT NULL DEFAULT 'ACTIVE',
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- 2. 登录令牌表（只存 Token 的 SHA-256 哈希，数据库泄露也不暴露原始令牌）
CREATE TABLE IF NOT EXISTS login_token (
    token_hash VARCHAR(64) PRIMARY KEY,
    user_id BIGINT NOT NULL,
    expires_at TIMESTAMP NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_login_token_user ON login_token(user_id);

-- 3. 聊天会话表（mode 仅区分 agent / kb，scope_tag 支持按文档标签过滤）
CREATE TABLE IF NOT EXISTS chat_session (
    id BIGSERIAL PRIMARY KEY,
    user_id BIGINT NOT NULL,
    mode VARCHAR(20) NOT NULL DEFAULT 'agent',
    title VARCHAR(200) NOT NULL DEFAULT '新会话',
    scope_tag VARCHAR(50),
    status VARCHAR(20) NOT NULL DEFAULT 'ACTIVE',
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_chat_session_user ON chat_session(user_id, status, updated_at DESC);

-- 4. 聊天消息表（记录一问一答及引用 JSON）
CREATE TABLE IF NOT EXISTS chat_message (
    id BIGSERIAL PRIMARY KEY,
    session_id BIGINT NOT NULL REFERENCES chat_session(id),
    user_id BIGINT NOT NULL,
    role VARCHAR(20) NOT NULL,
    content TEXT NOT NULL,
    status VARCHAR(20) NOT NULL DEFAULT 'DONE',
    citations JSONB,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_chat_message_session ON chat_message(session_id, id);

-- 5. 知识库文档主表
CREATE TABLE IF NOT EXISTS document (
    id BIGSERIAL PRIMARY KEY,
    user_id BIGINT NOT NULL,
    title VARCHAR(500) NOT NULL,
    file_name VARCHAR(255),
    tag VARCHAR(50),
    status VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    processing_started_at TIMESTAMP,
    processing_finished_at TIMESTAMP,
    error_message VARCHAR(500),
    full_text TEXT,
    char_count INT DEFAULT 0,
    doc_weight DECIMAL(3,2) DEFAULT 1.0,
    doc_type VARCHAR(20) DEFAULT 'PLAIN_TEXT',
    ingest_version BIGINT NOT NULL DEFAULT 0,
    is_deleted BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_document_user_id ON document(user_id);

-- 6. 异步入库本地消息表（Outbox + 乐观租约控制，保证不丢消息、不重复写脏分块）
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

-- 7. 文档向量分块表（pgvector HNSW 余弦距离索引）
CREATE TABLE IF NOT EXISTS document_chunk (
    id BIGSERIAL PRIMARY KEY,
    document_id BIGINT NOT NULL REFERENCES document(id),
    user_id BIGINT NOT NULL,
    content TEXT NOT NULL,
    embedding vector(1024),
    chunk_index INT NOT NULL DEFAULT 0,
    start_offset INT DEFAULT 0,
    end_offset INT DEFAULT 0,
    chunk_type VARCHAR(20) DEFAULT 'paragraph',
    metadata JSONB,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_chunk_embedding_hnsw ON document_chunk USING hnsw (embedding vector_cosine_ops);
CREATE INDEX IF NOT EXISTS idx_chunk_user_id ON document_chunk(user_id);
CREATE INDEX IF NOT EXISTS idx_chunk_document_id ON document_chunk(document_id);

-- 8. BM25 关键词倒排索引表
CREATE TABLE IF NOT EXISTS bm25_index (
    id BIGSERIAL PRIMARY KEY,
    chunk_id BIGINT NOT NULL REFERENCES document_chunk(id) ON DELETE CASCADE,
    user_id BIGINT NOT NULL,
    term VARCHAR(100) NOT NULL,
    tf INT NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_bm25_lookup ON bm25_index(user_id, term, tf DESC);
CREATE INDEX IF NOT EXISTS idx_bm25_chunk ON bm25_index(chunk_id);

