# RayAgent — 可溯源混合检索、自进化知识库与 ReAct 智能体工作台

基于 **Java 17 + Spring Boot 3.3 + MyBatis + PostgreSQL（pgvector）+ RabbitMQ + Redis + Vue 3 + Chrome MV3 扩展** 实现的流式多工具 Agent 与自进化个人知识库工作台。

项目采用**精简单模块架构**，去除黑盒框架与冗余抽象，使用原生 JDK `HttpClient`、`SseEmitter`、`CompletableFuture` 与传统 MyBatis XML，完整打通以下六条核心工程链路：

1. **流式 Agent 编排与运行中实时引导（Mid-Turn Steering）**：原生 SSE 增量解析、双层 `StreamCancelToken` 断连取消与单步 LLM 软中断、流式推理中实时转向纠偏、步数受控 ReAct 循环（联网搜索 + Tavily 搜图 + 网页抓取 SSRF 防护 + 知识库检索 + Wiki 查阅）、超步禁工具强制收口，以及 `ray-content` 富文本与 `html`/`svg`/`mermaid` 沙箱预览。
2. **可靠异步入库（Outbox + MQ）**：本地消息表（Outbox）+ RabbitMQ 发布确认与 `@ConditionalOnProperty` 可控装配、短事务拆分、乐观锁租约（`lease_token`）与版本号（`ingest_version`）防覆盖，支持分片列表与全文溯源定位。
3. **双路混合检索与溯源防幻觉**：`pgvector` 语义 + PostgreSQL 倒排表 BM25 双路并行召回（单路异常自动降级）、RRF（`k=60`）融合、Bigram 轻量重排、指代改写、零命中短路与拒答探测，前端解耦展示联网来源与知识库笔记片段。
4. **自进化 Wiki 与后台异步复盘**：文档入库自动触发 `DOC_COMPILE` 编译词条、定时/手动对话复盘提炼顽固知识盲区（`knowledge_gap`）并生成每日复盘报告、Wiki 版本历史（`wiki_revision`）支持自动生效与一键回滚，内置每日 Token 预算熔断与规则过滤。
5. **浏览器伴学与剪藏插件（Chrome / Edge MV3）**：零打包原生 MV3 扩展（`ray-agent-extension/`），提供任意网页划词伴学（零 `iframe` Shadow DOM 抽屉）、原生侧边栏、一键网页/选区剪藏直连异步入库、以及一键触发后台复盘。
6. **BYOK 多模型安全接入与离线消融评测**：每用户独立配置 OpenAI 兼容模型（`SecretCipher` AES 加密存储、`OutboundUrlPolicy` 域名白名单防 SSRF/DNS 重绑定、内置 DeepSeek / OpenAI / 智谱 / Kimi / 通义千问 / SiliconFlow / RayAPI 预设）；基于公开中文阅读理解数据集 CMRC 2018（150 题）的四路消融评测，支持 `mvn test` 一键复现。

---

## 系统架构

```mermaid
flowchart LR
    Client["Vue 3 昼夜双主题工作台<br/>Chrome / Edge MV3 插件"] -->|"POST /api/chat/stream & /steer"| Chat["ChatController & ChatService<br/>SSE 透传 / 双层 StreamCancelToken / Steering"]
    Client -->|"POST /api/account/llm*"| BYOK["AccountController & UserLlmConfigService<br/>AES 加密存储 + OutboundUrlPolicy 白名单"]

    Chat -->|"mode=agent"| ReAct["ReActAgentService<br/>有界循环 / 实时引导 / 超步收口"]
    ReAct --> LLM["LlmClient<br/>原生 HttpClient SSE 解析"]
    ReAct --> Tools["Agent 工具集<br/>WebSearch(含搜图) / WebFetch(SSRF防护)<br/>KbSearch / WikiBrowse"]

    Chat -->|"mode=kb"| RAG["RagChatService<br/>指代改写 / 实时引导 / 零命中短路 / 拒答探测"]
    RAG --> Hybrid["HybridRetriever<br/>CompletableFuture 并行召回 + RRF(k=60)"]
    Hybrid --> Dense["pgvector HNSW<br/>余弦向量检索"]
    Hybrid --> Sparse["Bm25Searcher<br/>倒排表算分 + Top-K 回表"]
    Hybrid --> Rerank["ChunkReranker<br/>Bigram 轻量精排"]

    Client -->|"POST /api/kb/upload<br/>(工作台上传 / 浏览器一键剪藏)"| Upload["KbController & IngestionService<br/>本地存文件 + 短事务写 Outbox"]
    Upload -->|"Broker Confirm + 定时补偿"| MQ["RabbitMQ<br/>ray.kb.ingest.q / ray.evo.q<br/>手动 ACK + 死信队列"]
    MQ --> Consumer["IngestionMqListener<br/>抢租约 -> 事务外 Tika/Embedding -> 核版本提交"]
    MQ --> EvoConsumer["EvolutionMqListener<br/>DOC_COMPILE / 夜间复盘 / Wiki 体检"]
    EvoConsumer --> Wiki["WikiService & EvolutionService<br/>版本回滚 / 盲区追踪 / 每日自测报告 / Token 熔断"]

    Consumer --> PG[("PostgreSQL 16 + pgvector<br/>13 张核心表 / 11 套 MyBatis XML")]
    Wiki --> PG
    Dense --> PG
    Sparse --> PG
    Chat --> PG
    BYOK --> PG
```

---

## 核心链路设计亮点

| 核心链路 | 关键实现 | 解决的工程问题 |
| :--- | :--- | :--- |
| **SSE 流式 ReAct 与实时引导** | 原生 `HttpClient` 逐行解析 OpenAI `data:` 帧 + `SseEmitter`（禁用 `X-Accel-Buffering`）+ 双层 `StreamCancelToken`（外层管 SSE 断连，子令牌支持 `POST /api/chat/steer` 软中断当前 LLM 推理并在下步注入用户引导）；工具调用期保留 `tool_call_id` 协议完整性；默认 `max-tokens=8192` 兼容长思维链推理模型 | 防止大模型无限调工具烧光 Token；推理半途发现方向偏差时无需等整轮结束即可实时纠偏；避免推理模型思考链耗尽 `max_tokens` 导致前端空回复 |
| **富文本、搜图与多源引用解耦** | `TavilyClient.searchWithImages` 返回精选配图，`ReActAgentService` 注入 `ray-content` 富文本规范，前端支持 Markdown 图片直出及 `html`/`svg`/`mermaid` 沙箱实时预览；前后端引用协议严格区分 `联网来源`（直达原网页）与 `知识库笔记片段`（定位分片/原文高亮） | 解决纯文本回复无法直出配图与可交互图表的问题，同时杜绝联网搜索结果被误展为知识库高相似度笔记卡片 |
| **Outbox 异步入库** | 源文件落盘后在短事务内同库写入 `document` 与 `document_ingestion_task`；定时扫描 + RabbitMQ Correlated Confirm 投递；消费者采用 `@ConditionalOnProperty` 避免与自动装配时序冲突；消费端**事务外**执行 Apache Tika 解析与批量 Embedding，提交前校验 `lease_token` 与 `ingest_version` | 避免事务内发 MQ 拖死连接或提交后宕机丢任务；防止 3~15s 长耗时 I/O 占满数据库连接池；在 At-Least-Once 投递和同名覆盖场景下杜绝重复写入与旧任务覆盖新文档 |
| **混合检索与防幻觉** | `CompletableFuture` 并行执行 `pgvector` 与 BM25 召回（单路异常自动降级）；RRF（`1/(60+rank)`）无量纲融合 + Bigram 精排；BM25 先按 `COUNT(DISTINCT chunk_id)` 聚合算分取 Top-K 再回表；零命中直接短路、生成后校验拒答以清除无效引用 | 兼顾语义泛化与专有名词/错误码精确匹配；消除向量余弦分与 BM25 分数量纲差异；避免检索为空时模型瞎编以及“嘴上拒答却附带引用卡片”的体验冲突 |
| **自进化 Wiki 与异步复盘** | 文档解析完成后自动触发 `DOC_COMPILE` 沉淀结构化词条；定时或手动触发对话复盘与 Wiki 健康检查（`ReviewRuleFilter` 过滤低价值对话 + `EvolutionGuardService` 每日 Token 预算熔断）；所有修订留存 `wiki_revision` 支持自动生效与一键回滚 | 让知识库从“静态文档堆”进化为“会自我整理的活 Wiki”，持续追踪高频卡壳盲区并产出每日复盘自测题，同时严格兜底后台 Token 成本 |
| **浏览器伴学与剪藏插件（MV3）** | 零打包 Chrome / Edge Manifest V3 扩展；划词 0ms 弹出 Shadow DOM 抽屉兼容 CSP 严格站点与 GitHub 代码页；支持一键剪藏选区/整页正文打包 Markdown 直连 `/api/kb/upload` 异步入库，并可一键触发复盘 | 打通“逛网页/读文档 -> 划词提问 -> 一键入库 -> 后台编译进 Wiki”的完整学习闭环 |
| **BYOK 安全接入与双主题 UI** | `AccountController` 支持用户自带任意 OpenAI 兼容模型与中转站，API Key 经 `SecretCipher` 加密落库，出站地址经 `OutboundUrlPolicy` 校验白名单并禁止私网访问；前端内置 **Claude 暖纸浅色** 与 **Antigravity 右隅微光深色** 昼夜双主题及配套淡入壁纸 | 满足个人多模型自由切换与开源部署安全边界（防 SSRF / DNS 重绑定），兼顾长时间阅读与编码的视觉舒适度 |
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
│   ├── controller/                               # 7 个入口：Auth / Account(BYOK) / Session / Chat(SSE & Steer) / Kb / Wiki / Evolution
│   ├── service/
│   │   ├── chat/                                 # ChatService, ReActAgentService, ChatSteeringRegistry, 4 个 AgentTool & SsrfGuard
│   │   ├── kb/ingestion/                         # Outbox 异步入库、MQ 分发/监听、Tika 分块与分片全文查询
│   │   ├── kb/rag/                               # RagChatService, HybridRetriever, Bm25Searcher, ChunkReranker
│   │   ├── wiki/ & evolution/                    # 自进化 Wiki 版本管理、盲区追踪、MQ 复盘流水线、规则过滤与 Token 预算熔断
│   │   ├── llm/                                  # UserLlmConfigService, LlmProbeClient（BYOK 探测与模型拉取）
│   │   ├── auth/ & session/                      # SHA-256 Token 登录态与会话消息管理
│   ├── client/                                   # LlmClient(SSE), LlmRuntimeContext, EmbeddingClient, TavilyClient(含搜图)
│   ├── mapper/ & entity/                         # 11 个传统 MyBatis Mapper 接口与 12 个实体类
│   ├── config/ & common/                         # 线程池、RabbitMQ 拓扑、SecretCipher、OutboundUrlPolicy、StreamCancelToken
├── src/main/resources/
│   ├── application.yml                           # 环境变量驱动配置
│   ├── schema.sql                                # 13 张核心表 + HNSW / Outbox / BM25 / Wiki 索引 DDL
│   ├── mapper/*.xml                              # 11 个 MyBatis SQL 映射文件（零自定义 TypeHandler）
│   └── static/                                   # 同步后的前端生产构建产物（支持单 JAR 启动全栈）
├── src/test/java/cn/ray/agent/                   # H2 PostgreSQL 模式全链路测试、Testcontainers pgvector 测试与 CMRC 2018 消融评测
├── eval/rag/                                     # 离线检索语料与 CMRC 2018 评测子集
├── deploy/                                       # PostgreSQL / RabbitMQ / env / systemd 部署模板
├── ray-agent-fronted/                            # Vue 3 昼夜双主题工作台（独立 pnpm 构建）
└── ray-agent-extension/                          # Chrome / Edge 零打包 MV3 浏览器伴学与剪藏插件
```

---

## 核心表结构（13 张表）

完整 DDL 见 [src/main/resources/schema.sql](src/main/resources/schema.sql)：

| 表名 | 职责与核心索引 |
| :--- | :--- |
| `sys_user` / `login_token` | 用户账号（含加密存储的 BYOK 模型配置）与登录令牌（仅落库 Token 的 SHA-256 哈希，不存明文） |
| `chat_session` / `chat_message` | 会话（`agent` / `kb` 模式、`scope_tag` 作用域、网页来源上下文与复盘游标）与消息记录（`citations JSONB` 持久化引用） |
| `document` | 知识库文档主表（含 `status`、`ingest_version` 版本号与逻辑删除标记） |
| `document_ingestion_task` | Outbox 本地消息表（`UNIQUE(document_id, document_version)`、投递调度索引、租约超时部分索引） |
| `document_chunk` | 文档分块与 1024 维向量表（`USING hnsw (embedding vector_cosine_ops)`） |
| `bm25_index` | BM25 倒排词项表（`idx_bm25_lookup(user_id, term, tf DESC)` 支持高效聚合与 Top-K 召回） |
| `wiki_page` / `wiki_revision` | 自进化 Wiki 词条主表与修订历史表（记录修改摘要、来源文档/会话及快照，支持自动生效与一键回滚） |
| `knowledge_gap` | 对话复盘与用户纠偏沉淀的顽固知识盲区记录，支持关联回写至指定 Wiki 词条 |
| `evolution_task` | 自进化异步任务表（`DOC_COMPILE` / `DAILY_REVIEW` / `WIKI_LINT`），走 `ray.evo.q` 异步消费 |
| `daily_review_report` | 每日复盘与自测报告（汇总当日盲区、Wiki 增量变更与面试/复习自测题） |

---

## 核心 API 速览

| 模块 | 方法与路径 | 说明 |
| :--- | :--- | :--- |
| **认证** | `POST /api/auth/login`、`POST /api/auth/logout`、`GET /api/auth/me` | 登录签发 Bearer Token、注销与身份查询 |
| **BYOK 模型** | `GET/POST /api/account/llm`、`POST /api/account/llm/test`、`POST /api/account/llm/models` | 查询/加密保存个人模型配置、连通性探测与上游可用模型拉取 |
| **会话** | `POST/GET /api/sessions`、`GET /api/sessions/{id}/messages`、`PATCH/DELETE /api/sessions/{id}` | 会话创建（指定 `mode` 与 `scopeTag`）、历史消息查询、重命名与删除 |
| **流式对话与引导** | `POST /api/chat/stream`、`POST /api/chat/steer` | SSE 流式对话（`agent` / `kb`）与流式推理运行中实时引导转向 |
| **知识库** | `POST /api/kb/upload`、`GET /api/kb/ingestion-tasks/{taskId}`、`GET /api/kb/documents`、`GET /api/kb/tags`、`GET /api/kb/documents/{id}/chunks`、`GET /api/kb/documents/{id}/full-text`、`DELETE /api/kb/documents/{id}` | 上传 `pdf/docx/txt/md`（支持 `overwrite=true` 覆盖）、轮询入库任务、分页列表、分片与全文溯源查看、删除 |
| **自进化 Wiki** | `GET/PATCH/DELETE /api/wiki/pages[/{id}]`、`GET /api/wiki/revisions`、`POST /api/wiki/revisions/{id}/apply\|rollback`、`GET/POST /api/wiki/gaps`、`POST /api/wiki/gaps/{id}/resolve`、`POST /api/wiki/lint` | Wiki 词条维护、修订应用/一键回滚、知识盲区管理与规则体检 |
| **后台复盘与报告** | `POST /api/evolution/review/trigger`、`POST /api/evolution/lint/trigger`、`GET /api/evolution/tasks[/{id}]`、`GET /api/evolution/budget`、`GET /api/reports/daily\|recent` | 手动触发复盘/体检、任务进度与每日 Token 预算查询、每日复盘自测报告 |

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

测试套件分为三层，运行 `mvn -B test` 即可自动执行全部 **36 个用例**：

1. **业务链路单测/集成测（H2 PostgreSQL 模式）**：无需本地数据库、RabbitMQ、Redis 或外部 API Key，覆盖 SSE 流解析与心跳取消、**运行中实时引导与 Tavily 搜图（`ChatSteeringAndMediaFlowTest`）**、Outbox 异步入库、Hybrid RAG 降级、**自进化 Wiki 与复盘预算熔断（`WikiAndEvolutionFlowTest`）**、Query Embedding 缓存、SSRF 防护与 Micrometer 指标。
2. **真实 PostgreSQL + pgvector 集成测（Testcontainers）**：`PgVectorIntegrationTest` 拉起 `pgvector/pgvector:pg16` 并加载生产 `schema.sql`，真实验证 `<=>` 余弦距离排序、HNSW 索引、BM25 SQL 与多实例 `FOR UPDATE SKIP LOCKED` 并发抢占（本地未安装 Docker 时自动跳过，CI 环境真实执行）。
3. **CMRC 2018 评测回归门槛**：`Cmrc2018AblationEvaluationTest` 除生成四路消融报告外，强制断言完整管线 `Hit@1 >= 75%`、`MRR@5 >= 0.85` 且严格优于纯向量基线，防止后续改动导致检索质量退化。

```bash
# 运行全部 36 个用例（无 Docker 环境自动跳过 3 个 Testcontainers 用例，CI 环境全量执行）
mvn -B test

# 单独运行 CMRC 2018 四路消融评测并生成报告
mvn -B test -Dtest=Cmrc2018AblationEvaluationTest
```

### 2. 本地完整运行后端服务

前置依赖：**JDK 17+**、**Maven 3.9+**、**PostgreSQL 15+（启用 `pgvector` 扩展）**、**RabbitMQ 3.12+**（可选 **Redis 7+** 用于 Query Embedding 缓存）。

1. 创建 PostgreSQL 数据库（默认 `ragdb`）并安装 `pgvector`，应用启动时会自动执行 [schema.sql](src/main/resources/schema.sql)。
2. 配置环境变量（参考 [deploy/ray-agent.env.template](deploy/ray-agent.env.template) 或本地配置文件）：

```powershell
$env:PG_USERNAME = 'postgres'
$env:PG_PASSWORD = '<PostgreSQL 密码>'
$env:RABBITMQ_USERNAME = 'rayagent'
$env:RABBITMQ_PASSWORD = '<RabbitMQ 密码>'

# OpenAI 兼容对话模型（如 DeepSeek / OpenAI / Qwen / SiliconFlow / 自定义中转站）
$env:LLM_API_URL = 'https://api.deepseek.com'
$env:LLM_API_KEY = '<LLM API Key>'
$env:LLM_MODEL = 'deepseek-chat'
$env:LLM_MAX_TOKENS = '8192'

# BYOK 密钥对称加密与出站白名单（生产环境建议显式配置）
$env:APP_CRYPTO_SECRET = '<至少 32 位随机密钥>'
$env:LLM_ALLOWED_HOSTS = 'api.deepseek.com,api.openai.com,open.bigmodel.cn,api.moonshot.cn,dashscope.aliyuncs.com,api.siliconflow.cn'

# Embedding 模型（默认 1024 维 BAAI/bge-m3；本地纯调试可设 EMBEDDING_LOCAL_FALLBACK=true）
$env:SILICONFLOW_API_KEY = '<Embedding API Key>'

# 可选：Tavily 联网搜索与搜图（agent 模式调用 web_search 工具时使用）
$env:TAVILY_API_KEY = '<Tavily API Key>'

# 可选：自进化 Wiki 与复盘配置（默认值如下）
$env:WIKI_AUTO_APPLY = 'true'
$env:EVOLUTION_DAILY_TOKEN_BUDGET = '50000'
```

3. 启动服务（默认监听 `http://localhost:9090`，仓库已同步最新前端静态产物，启动后即可直接访问完整 Web 工作台）：

```bash
mvn spring-boot:run
# 或打包运行
mvn clean package -DskipTests
java -jar target/ray-agent-1.0.0-SNAPSHOT.jar
```

> 完整配置项见 [src/main/resources/application.yml](src/main/resources/application.yml)；本地调试接口时可临时设置 `AUTH_TOKEN_REQUIRED=false` 跳过 Token 校验。

### 3. 前端工作台开发（可选）

前端位于 [ray-agent-fronted/](ray-agent-fronted/)，独立使用 `pnpm` 构建（开发端口 `5173`，代理至 `9090`）：

```bash
cd ray-agent-fronted
pnpm install --frozen-lockfile
pnpm dev

# 构建并同步静态资源到 src/main/resources/static/（单 JAR 交付）
pnpm build:sync
```

### 4. 安装 Chrome / Edge 浏览器伴学插件（可选）

1. 打开 `chrome://extensions/` 或 `edge://extensions/`，开启 **开发者模式**。
2. 点击 **加载已解压的扩展程序**，选择仓库内的 [ray-agent-extension/](ray-agent-extension/README.md) 目录。
3. 在插件右上角 `⚙` 填入你的 RayAgent 服务地址（本地 `http://localhost:9090` 或云端域名）并登录，即可在任意网页划词伴学、一键剪藏入库与触发后台复盘。

---

## 致谢与开源协议

- **代码协议**：本项目源代码采用 [MIT License](LICENSE) 开源。
- **评测数据声明**：`eval/rag/cmrc2018/` 包含从公开数据集 **CMRC 2018**（EMNLP 2019，`ymcui/cmrc2018` dev 集）抽取的评测子集，该目录数据单独遵循 **CC-BY-SA-4.0** 协议，使用与再分发请保留原数据集署名。
