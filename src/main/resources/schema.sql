-- 启用 pgvector 与 pg_trgm 扩展（支持 1024 维向量 HNSW 检索与 Wiki 标题/摘要模糊检索）
CREATE EXTENSION IF NOT EXISTS vector;
CREATE EXTENSION IF NOT EXISTS pg_trgm;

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

-- 3. 聊天会话表（mode 仅区分 agent / kb，scope_tag 支持按文档标签过滤；支持浏览器划词来源与异步复盘状态）
CREATE TABLE IF NOT EXISTS chat_session (
    id BIGSERIAL PRIMARY KEY,
    user_id BIGINT NOT NULL,
    mode VARCHAR(20) NOT NULL DEFAULT 'agent',
    title VARCHAR(200) NOT NULL DEFAULT '新会话',
    scope_tag VARCHAR(50),
    source_channel VARCHAR(20) NOT NULL DEFAULT 'WEB',
    selected_text TEXT,
    source_url VARCHAR(1024),
    review_status VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    status VARCHAR(20) NOT NULL DEFAULT 'ACTIVE',
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
ALTER TABLE chat_session ADD COLUMN IF NOT EXISTS source_channel VARCHAR(20) NOT NULL DEFAULT 'WEB';
ALTER TABLE chat_session ADD COLUMN IF NOT EXISTS selected_text TEXT;
ALTER TABLE chat_session ADD COLUMN IF NOT EXISTS source_url VARCHAR(1024);
ALTER TABLE chat_session ADD COLUMN IF NOT EXISTS review_status VARCHAR(20) NOT NULL DEFAULT 'PENDING';
CREATE INDEX IF NOT EXISTS idx_chat_session_user ON chat_session(user_id, status, updated_at DESC);
CREATE INDEX IF NOT EXISTS idx_chat_session_review ON chat_session(user_id, review_status, created_at);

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
    chunk_count INT NOT NULL DEFAULT 0,
    total_tokens BIGINT NOT NULL DEFAULT 0,
    ingest_version BIGINT NOT NULL DEFAULT 0,
    is_deleted BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
ALTER TABLE document ADD COLUMN IF NOT EXISTS chunk_count INT NOT NULL DEFAULT 0;
ALTER TABLE document ADD COLUMN IF NOT EXISTS total_tokens BIGINT NOT NULL DEFAULT 0;
CREATE INDEX IF NOT EXISTS idx_document_user_id ON document(user_id);
CREATE INDEX IF NOT EXISTS idx_doc_user_ready_stats ON document(user_id, is_deleted, status, chunk_count, total_tokens);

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
    token_count INT NOT NULL DEFAULT 0,
    metadata JSONB,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
ALTER TABLE document_chunk ADD COLUMN IF NOT EXISTS token_count INT NOT NULL DEFAULT 0;
CREATE INDEX IF NOT EXISTS idx_chunk_embedding_hnsw ON document_chunk USING hnsw (embedding vector_cosine_ops);
CREATE INDEX IF NOT EXISTS idx_chunk_user_id ON document_chunk(user_id);
CREATE INDEX IF NOT EXISTS idx_chunk_document_id ON document_chunk(document_id);
CREATE INDEX IF NOT EXISTS idx_chunk_user_doc_token ON document_chunk(user_id, document_id, token_count);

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
CREATE INDEX IF NOT EXISTS idx_bm25_user_term_chunk ON bm25_index(user_id, term, chunk_id, tf);
CREATE INDEX IF NOT EXISTS idx_bm25_chunk ON bm25_index(chunk_id);

-- 老库幂等回填历史分块 token_count 与文档汇总统计（仅当存在未回填记录时更新）
UPDATE document_chunk dc
SET token_count = agg.total_tf
FROM (
    SELECT bi.chunk_id, SUM(bi.tf) AS total_tf
    FROM bm25_index bi
    JOIN document_chunk c ON c.id = bi.chunk_id
    WHERE c.token_count = 0
    GROUP BY bi.chunk_id
) agg
WHERE dc.id = agg.chunk_id
  AND dc.token_count = 0;

UPDATE document d
SET chunk_count = agg.cnt,
    total_tokens = agg.tot
FROM (
    SELECT c.document_id, COUNT(*) AS cnt, COALESCE(SUM(c.token_count), 0) AS tot
    FROM document_chunk c
    JOIN document doc ON doc.id = c.document_id
    WHERE c.token_count > 0
      AND doc.chunk_count = 0
      AND doc.status = 'READY'
      AND doc.is_deleted = FALSE
    GROUP BY c.document_id
) agg
WHERE d.id = agg.document_id
  AND d.chunk_count = 0
  AND d.status = 'READY'
  AND d.is_deleted = FALSE;

-- 9. 自进化 Wiki 主题页 / 顽固盲区统一认知表（合二为一：结构化百科 + ask_count 盲区记忆）
CREATE TABLE IF NOT EXISTS wiki_page (
    id BIGSERIAL PRIMARY KEY,
    user_id BIGINT NOT NULL,
    slug VARCHAR(120) NOT NULL,
    title VARCHAR(200) NOT NULL,
    domain VARCHAR(64) NOT NULL DEFAULT '通用',
    summary TEXT NOT NULL DEFAULT '',
    content_md TEXT NOT NULL DEFAULT '',
    summary_embedding vector(1024),
    links_json JSONB NOT NULL DEFAULT '[]'::jsonb,
    tags_json JSONB NOT NULL DEFAULT '[]'::jsonb,
    version INT NOT NULL DEFAULT 1,
    ask_count INT NOT NULL DEFAULT 1,
    mastery_status VARCHAR(20) NOT NULL DEFAULT 'LEARNING',
    source_doc_ids JSONB NOT NULL DEFAULT '[]'::jsonb,
    source_session_ids JSONB NOT NULL DEFAULT '[]'::jsonb,
    last_asked_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    last_reviewed_at TIMESTAMP,
    is_deleted BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (user_id, slug)
);
CREATE INDEX IF NOT EXISTS idx_wiki_page_user_ask ON wiki_page(user_id, is_deleted, ask_count DESC, updated_at DESC);
CREATE INDEX IF NOT EXISTS idx_wiki_page_user_domain ON wiki_page(user_id, is_deleted, domain);
CREATE INDEX IF NOT EXISTS idx_wiki_page_title_trgm ON wiki_page USING gin (title gin_trgm_ops);
CREATE INDEX IF NOT EXISTS idx_wiki_page_summary_hnsw ON wiki_page USING hnsw (summary_embedding vector_cosine_ops);

-- 10. Wiki 进化修订与版本快照表（支持自动生效后的可审计 Diff 与一键回滚）
CREATE TABLE IF NOT EXISTS wiki_revision (
    id BIGSERIAL PRIMARY KEY,
    user_id BIGINT NOT NULL,
    page_id BIGINT REFERENCES wiki_page(id),
    base_version INT NOT NULL DEFAULT 0,
    target_version INT NOT NULL DEFAULT 1,
    trigger_type VARCHAR(30) NOT NULL,
    action VARCHAR(20) NOT NULL,
    proposed_title VARCHAR(200) NOT NULL,
    proposed_summary TEXT NOT NULL DEFAULT '',
    proposed_content TEXT NOT NULL DEFAULT '',
    previous_title VARCHAR(200),
    previous_summary TEXT,
    previous_content TEXT,
    diff_summary TEXT NOT NULL DEFAULT '',
    conflict_note TEXT,
    source_ref_json JSONB NOT NULL DEFAULT '{}'::jsonb,
    status VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_wiki_revision_user_status ON wiki_revision(user_id, status, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_wiki_revision_page ON wiki_revision(page_id, created_at DESC);

-- 11. 知识缺口 / 盲区追踪表（静默沉淀 RAG 零命中、拒答与用户纠偏）
CREATE TABLE IF NOT EXISTS knowledge_gap (
    id BIGSERIAL PRIMARY KEY,
    user_id BIGINT NOT NULL,
    session_id BIGINT,
    question TEXT NOT NULL,
    selected_text TEXT,
    user_feedback TEXT,
    trigger_reason VARCHAR(30) NOT NULL,
    status VARCHAR(20) NOT NULL DEFAULT 'OPEN',
    resolved_revision_id BIGINT,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_knowledge_gap_user_status ON knowledge_gap(user_id, status, created_at DESC);

-- 12. 统一后台进化与复盘异步任务表（承接 DOC_COMPILE / SESSION_REVIEW / WIKI_LINT）
CREATE TABLE IF NOT EXISTS evolution_task (
    id VARCHAR(64) PRIMARY KEY,
    user_id BIGINT NOT NULL,
    task_type VARCHAR(30) NOT NULL,
    biz_date DATE,
    trigger_source VARCHAR(20) NOT NULL DEFAULT 'MANUAL',
    idempotent_key VARCHAR(128) NOT NULL UNIQUE,
    payload_json JSONB,
    status VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    attempts INT NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    lease_token VARCHAR(64),
    lease_until TIMESTAMP,
    result_summary TEXT,
    error_message VARCHAR(500),
    finished_at TIMESTAMP,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_evo_task_user ON evolution_task(user_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_evo_task_dispatch ON evolution_task(status, next_attempt_at);

-- 13. 每日复盘与自进化日报表（含 3 道结构化交互自测题，支持幂等刷新）
CREATE TABLE IF NOT EXISTS daily_review_report (
    id BIGSERIAL PRIMARY KEY,
    user_id BIGINT NOT NULL,
    report_date DATE NOT NULL,
    total_sessions INT NOT NULL DEFAULT 0,
    new_wiki_count INT NOT NULL DEFAULT 0,
    merged_wiki_count INT NOT NULL DEFAULT 0,
    blind_spot_hit_count INT NOT NULL DEFAULT 0,
    gap_resolved_count INT NOT NULL DEFAULT 0,
    summary_md TEXT NOT NULL,
    quiz_json JSONB NOT NULL DEFAULT '[]'::jsonb,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (user_id, report_date)
);
CREATE INDEX IF NOT EXISTS idx_daily_report_user_date ON daily_review_report(user_id, report_date DESC);

