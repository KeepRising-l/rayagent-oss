# RayAgent — 可溯源混合检索与 ReAct 智能体引擎

基于 **Java 17 + Spring Boot 3.3 + MyBatis + PostgreSQL（pgvector）+ RabbitMQ** 实现的流式多工具 Agent 与知识库问答引擎。

项目采用**精简单模块架构**，去除黑盒框架与冗余抽象，使用原生 JDK `HttpClient`、`SseEmitter`、`CompletableFuture` 与传统 MyBatis XML，完整打通以下四条核心工程链路：

1. **流式 Agent 编排**：原生 SSE 增量解析与断连取消、步数受控 ReAct 循环、超步禁工具强制收口、滑动窗口与 JSONB 持久化。
2. **可靠异步入库**：本地消息表（Outbox）+ RabbitMQ 发布确认、短事务拆分、乐观锁租约（`lease_token`）与版本号（`ingest_version`）防覆盖。
3. **混合检索与溯源防幻觉**：`pgvector` 语义 + PostgreSQL 倒排表 BM25 双路并行召回（异常降级）、RRF（`k=60`）融合、Bigram 轻量重排、指代改写、零命中短路与拒答探测。
4. **离线消融评测**：基于公开中文阅读理解数据集 CMRC 2018（150 题）的四路对照评测，支持 `mvn test` 一键复现并输出 Markdown 评测报告。

---

## 系统架构

```mermaid
flowchart LR
    Client["Client / Vue 3"] -->|POST /api/chat/stream| Chat["ChatController & ChatService<br/>SSE 透传 / AtomicBoolean 取消"]
    Chat -->|mode=agent| ReAct["ReActAgentService<br/>有界循环 + 超步收口"]
    ReAct --> LLM["LlmClient<br/>原生 HttpClient SSE 解析"]
    ReAct --> Tools["WebSearchTool<br/>Tavily 联网搜索"]

    Chat -->|mode=kb| RAG["RagChatService<br/>指代改写 / 零命中短路 / 拒答探测"]
    RAG --> Hybrid["HybridRetriever<br/>CompletableFuture 并行召回 + RRF(k=60)"]
    Hybrid --> Dense["pgvector HNSW<br/>余弦向量检索"]
    Hybrid --> Sparse["Bm25Searcher<br/>倒排表算分 + Top-K 回表"]
    Hybrid --> Rerank["ChunkReranker<br/>Bigram 轻量精排"]

    Client -->|POST /api/kb/upload| Upload["KbController & IngestionService<br/>本地存文件 + 短事务写 Outbox"]
    Upload -->|Scheduled + Broker Confirm| MQ["RabbitMQ<br/>手动 ACK + 死信队列"]
    MQ --> Consumer["IngestionMqListener<br/>抢租约 -> 事务外 Tika/Embedding -> 核版本提交"]
    Consumer --> PG[("PostgreSQL 16 + pgvector<br/>8 张核心表 / MyBatis XML")]
    Dense --> PG
    Sparse --> PG
    Chat --> PG
```

---

## 核心链路设计亮点

| 核心链路 | 关键实现 | 解决的工程问题 |
| :--- | :--- | :--- |
| **SSE 流式 ReAct Agent** | 原生 `HttpClient` 逐行解析 OpenAI `data:` 帧 + `SseEmitter`（禁用 `X-Accel-Buffering`）+ `AtomicBoolean` 取消信号；`maxSteps` 有界循环与超步空工具列表兜底 | 防止大模型无限调工具烧光 Token；前端断开连接时第一时间中止上游推理；Nginx 反代下避免缓冲导致打字机失效 |
| **Outbox 异步入库** | 源文件落盘后在短事务内同库写入 `document` 与 `document_ingestion_task`；定时扫描 + RabbitMQ Correlated Confirm 投递；消费端**事务外**执行 Apache Tika 解析与批量 Embedding，提交前校验 `lease_token` 与 `ingest_version` | 避免事务内发 MQ 拖死连接或提交后宕机丢任务；防止 3~15s 长耗时 I/O 占满数据库连接池；在 At-Least-Once 投递和同名覆盖场景下杜绝重复写入与旧任务覆盖新文档 |
| **混合检索与防幻觉** | `CompletableFuture` 并行执行 `pgvector` 与 BM25 召回（单路异常自动降级）；RRF（`1/(60+rank)`）无量纲融合 + Bigram 精排；BM25 先按 `COUNT(DISTINCT chunk_id)` 聚合算分取 Top-K 再回表；零命中直接短路、生成后校验拒答以清除无效引用 | 兼顾语义泛化与专有名词/错误码精确匹配；消除向量余弦分与 BM25 分数量纲差异；避免检索为空时模型瞎编以及“嘴上拒答却附带引用卡片”的体验冲突 |
| **离线消融评测** | 在 CMRC 2018 评测子集（42 篇 / 168 分块 / 150 题）上自动化跑通四路对照，计算 `Hit@1`、`Hit@3`、`Hit@5`、`MRR@5`、`NDCG@5` | 用可复现的量化指标验证混合检索与重排的真实增益，而不是靠主观体感调参 |

---

## CMRC 2018 离线四路消融评测结果

基于 [eval/rag/cmrc2018](eval/rag/cmrc2018)（42 篇文档 / 168 个分块 / 150 条评测问题），运行 `mvn test -Dtest=Cmrc2018AblationEvaluationTest` 即可一键复现以下实测数据（自动生成报告至 `target/evaluation/cmrc2018-ablation.md`）：

| 检索方案 | Hit@1 | Hit@3 | Hit@5 | MRR@5 | NDCG@5 |
| :--- | :---: | :---: | :---: | :---: | :---: |
| Dense-Only（纯向量） | 65.33% | 95.33% | 98.67% | 0.7947 | 0.8436 |
| BM25-Only（纯关键词） | 74.67% | 97.33% | 99.33% | 0.8572 | 0.8922 |
| Hybrid-RRF（双路并行 + RRF） | 73.33% | 97.33% | 99.33% | 0.8513 | 0.8878 |
| **Hybrid-RRF + Bigram Rerank（完整方案）** | **78.00%** | **98.67%** | **99.33%** | **0.8772** | **0.9072** |

> 完整方案相比纯向量基线：**Hit@1 提升 +12.67pt**（`65.33% -> 78.00%`），**MRR@5 提升 +0.0825**（`0.7947 -> 0.8772`），**Hit@3 达到 98.67%**。

---

## 目录结构

```text
.
├── pom.xml                                       # Spring Boot 3.3.4 + MyBatis 3.0.3 单模块配置
├── src/main/java/cn/ray/agent/
│   ├── controller/                               # Auth / Session / Chat(SSE) / Kb 接口入口
│   ├── service/
│   │   ├── chat/                                 # ChatService, ReActAgentService, WebSearchTool
│   │   ├── kb/ingestion/                         # Outbox 异步入库、定时调度、MQ 监听、Tika 分块
│   │   ├── kb/rag/                               # RagChatService, HybridRetriever, Bm25Searcher, ChunkReranker
│   │   ├── kb/eval/                              # RagEvaluator 四路消融评测引擎
│   │   ├── auth/ & session/                      # SHA-256 Token 登录态与会话消息管理
│   ├── client/                                   # LlmClient(SSE), EmbeddingClient, TavilyClient
│   ├── mapper/ & entity/                         # 6 个传统 MyBatis Mapper 接口与 7 个实体类
│   ├── config/ & common/                         # 线程池、RabbitMQ 拓扑、统一鉴权与异常处理
├── src/main/resources/
│   ├── application.yml                           # 环境变量驱动配置
│   ├── schema.sql                                # 8 张核心表 + HNSW / Outbox / BM25 索引 DDL
│   └── mapper/*.xml                              # 6 个 MyBatis SQL 映射文件（零自定义 TypeHandler）
├── src/test/java/cn/ray/agent/                   # H2 PostgreSQL 模式全链路单测/集成测与消融评测
├── eval/rag/                                     # 离线检索语料与 CMRC 2018 评测子集
├── deploy/                                       # PostgreSQL / RabbitMQ / systemd 部署模板
└── ray-agent-fronted/                            # Vue 3 前端工程（独立 pnpm 构建）
```

---

## 核心表结构（8 张表）

完整 DDL 见 [src/main/resources/schema.sql](src/main/resources/schema.sql)：

| 表名 | 职责与核心索引 |
| :--- | :--- |
| `sys_user` / `login_token` | 用户账号与登录令牌（仅落库 Token 的 SHA-256 哈希，不存明文） |
| `chat_session` / `chat_message` | 会话（`agent` / `kb` 模式、`scope_tag` 作用域）与消息记录（`citations JSONB` 持久化引用） |
| `document` | 知识库文档主表（含 `status`、`ingest_version` 版本号与逻辑删除标记） |
| `document_ingestion_task` | Outbox 本地消息表（`UNIQUE(document_id, document_version)`、投递调度索引、租约超时部分索引） |
| `document_chunk` | 文档分块与 1024 维向量表（`USING hnsw (embedding vector_cosine_ops)`） |
| `bm25_index` | BM25 倒排词项表（`idx_bm25_lookup(user_id, term, tf DESC)` 支持高效聚合与 Top-K 召回） |

---

## 核心 API 速览

| 模块 | 方法与路径 | 说明 |
| :--- | :--- | :--- |
| **认证** | `POST /api/auth/login`、`POST /api/auth/logout`、`GET /api/auth/me` | 登录签发 Bearer Token、注销与身份查询 |
| **会话** | `POST/GET /api/sessions`、`GET /api/sessions/{id}/messages`、`PATCH/DELETE /api/sessions/{id}` | 会话创建（指定 `mode` 与 `scopeTag`）、历史消息查询、重命名与删除 |
| **流式对话** | `POST /api/chat/stream` | SSE 流式对话（`mode`: `agent` 联网 ReAct / `kb` 知识库混合 RAG） |
| **知识库** | `POST /api/kb/upload`、`GET /api/kb/ingestion-tasks/{taskId}`、`GET /api/kb/documents`、`GET /api/kb/tags`、`DELETE /api/kb/documents/{id}` | 上传 `pdf/docx/txt/md`（支持 `overwrite=true` 覆盖）、轮询异步入库任务、分页列表与删除 |

---

## 可观测性与监控指标

项目接入 **Spring Boot Actuator + Micrometer + Prometheus**，管理端口与业务端口物理隔离（默认监听 `127.0.0.1:9091`，仅本机或内网采集器可访问，公网不可达；暴露 `health` / `metrics` / `prometheus`）：

| 指标名 | 类型 | 标签 | 说明 |
| :--- | :---: | :---: | :--- |
| `rag.recall.duration` | Timer | `path=dense\|bm25` | 语义向量路与 BM25 关键词路各自召回耗时 |
| `rag.recall.degraded` | Counter | `path=dense\|bm25` | 单路召回异常触发自动降级的次数 |
| `llm.tokens` | Counter | `mode=kb\|agent` | RAG 与 ReAct 两种模式累计消耗的 Token 数 |
| `chat.sse.active` | Gauge | — | 当前活跃的 SSE 流式长连接数（异常/取消/拒绝均保证归零） |

---

## 快速开始

### 1. 测试策略与一键验证（含真实 pgvector 与评测回归门槛）

测试套件分为三层，运行 `mvn -B test` 即可自动执行全部 25 个用例：

1. **业务链路单测/集成测（H2 PostgreSQL 模式）**：无需本地数据库、RabbitMQ、Redis 或外部 API Key，覆盖 SSE 流解析、心跳断连取消、Outbox 异步入库、Hybrid RAG 降级、Query Embedding 缓存与 SSRF 防护、Micrometer 指标。
2. **真实 PostgreSQL + pgvector 集成测（Testcontainers）**：`PgVectorIntegrationTest` 拉起 `pgvector/pgvector:pg16` 并加载生产 `schema.sql`，真实验证 `<=>` 余弦距离排序、HNSW 索引、BM25 SQL 与多实例 `FOR UPDATE SKIP LOCKED` 并发抢占（本地未安装 Docker 时自动跳过，GitHub Actions 上真实执行）。
3. **CMRC 2018 评测回归门槛**：`Cmrc2018AblationEvaluationTest` 除生成四路消融报告外，强制断言完整管线 `Hit@1 >= 75%`、`MRR@5 >= 0.85` 且严格优于纯向量基线，防止后续改动导致检索质量退化。

```bash
# 运行全部 25 个用例（无 Docker 环境自动跳过 3 个 Testcontainers 用例，CI 环境全量执行）
mvn -B test

# 单独运行 CMRC 2018 四路消融评测并生成报告
mvn -B test -Dtest=Cmrc2018AblationEvaluationTest
```

### 2. 本地完整运行后端服务

前置依赖：**JDK 17+**、**Maven 3.9+**、**PostgreSQL 15+（启用 `pgvector` 扩展）**、**RabbitMQ 3.12+**。

1. 创建 PostgreSQL 数据库（默认 `ragdb`）并安装 `pgvector`，应用启动时会自动执行 [schema.sql](src/main/resources/schema.sql)。
2. 配置环境变量（或复制 [config/application-local.yml.template](config/application-local.yml.template) 为 `src/main/resources/application-local.yml`）：

```powershell
$env:PG_USERNAME = 'postgres'
$env:PG_PASSWORD = '<PostgreSQL 密码>'
$env:RABBITMQ_USERNAME = 'rayagent'
$env:RABBITMQ_PASSWORD = '<RabbitMQ 密码>'

# OpenAI 兼容对话模型（如 DeepSeek / Qwen / SiliconFlow）
$env:LLM_API_URL = 'https://api.deepseek.com'
$env:LLM_API_KEY = '<LLM API Key>'
$env:LLM_MODEL = 'deepseek-chat'

# Embedding 模型（默认 1024 维 BAAI/bge-m3；本地纯调试可设 EMBEDDING_LOCAL_FALLBACK=true）
$env:SILICONFLOW_API_KEY = '<Embedding API Key>'

# 可选：Tavily 联网搜索（agent 模式调用 web_search 工具时使用）
$env:TAVILY_API_KEY = '<Tavily API Key>'
```

3. 启动服务（默认监听 `http://localhost:9090`）：

```bash
mvn spring-boot:run
# 或打包运行
mvn clean package -DskipTests
java -jar target/ray-agent-1.0.0-SNAPSHOT.jar
```

> 完整配置项见 [src/main/resources/application.yml](src/main/resources/application.yml)；本地调试接口时可临时设置 `AUTH_TOKEN_REQUIRED=false` 跳过 Token 校验。

### 3. 前端开发（可选）

前端位于 [ray-agent-fronted/](ray-agent-fronted/README.md)，独立使用 `pnpm` 构建（开发端口 `5173`，代理至 `9090`）：

```bash
cd ray-agent-fronted
pnpm install --frozen-lockfile
pnpm dev
```

---

## 致谢与开源协议

- **代码协议**：本项目源代码采用 [MIT License](LICENSE) 开源。
- **评测数据声明**：`eval/rag/cmrc2018/` 包含从公开数据集 **CMRC 2018**（EMNLP 2019，`ymcui/cmrc2018` dev 集）抽取的评测子集，该目录数据单独遵循 **CC-BY-SA-4.0** 协议，使用与再分发请保留原数据集署名。
