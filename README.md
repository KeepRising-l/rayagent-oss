# RayAgent · 个人知识库与 ReAct 智能助手

RayAgent 面向可控执行与混合检索，支持多格式文档异步入库、带引用的知识库问答与联网工具调用。后端采用 Java 17、Spring Boot 3.3.4 和三个 Maven 模块（`ray-agent-domain`、`ray-agent-application`、`ray-agent-runtime`），前端采用 Vue 3，业务数据与向量存储于 PostgreSQL + pgvector，文档后台任务通过 RabbitMQ 调度。

## 主要能力

| 能力 | 当前实现 |
| --- | --- |
| 文档入库 | MD、TXT、PDF、DOCX 解析；自适应分块、批量向量化；数据库持久化任务、RabbitMQ 投递、租约续期与重试 |
| 混合检索 | 向量与 BM25 并行召回、RRF 排名融合、多维规则精排；检索受用户与标签作用域约束 |
| 多轮追问 | 保存会话来源、主题和当前文档；多文档指代先澄清，选定对象后收窄检索 |
| ReAct 执行 | 多步工具循环，同一步多工具并发执行，结果按原调用顺序回填；单工具超时作为工具错误交给模型 |
| 执行治理 | 模型及工具次数预算、总耗时预算、取消传播、SSE 请求标识与结构化运行日志 |
| 业务闭环 | 搜索结果经确认写回、长期记忆、单文档长上下文精读、用户与管理员功能 |
| 模型配置 | 用户自带兼容模型服务的 Base URL、Key、模型名；Key 加密存储，出站地址受策略约束 |

### 模式与信息来源

| 请求模式 | 行为 |
| --- | --- |
| `auto` | 结合本轮指令和有界会话状态确定来源；私有资料问题走固定 RAG，公开问题由 ReAct 决定是否搜索，来源冲突先澄清 |
| `kb` | 在本人指定作用域内执行固定 RAG，不调用公网搜索工具 |
| `agent` | 使用普通 ReAct，可调用联网搜索，不自动检索私有知识库 |
| `direct` | 不开放联网搜索，直接生成回答 |

“不要联网”会收紧本轮搜索权限。显式保存记忆请求使用单独的受限工具路径。知识库模式仍可能调用外部 Embedding 和回答模型服务，是否完全离线取决于部署配置。

`RagSearchTool` 与多跳装配测试已经存在，默认聊天入口尚未挂载该工具。当前知识库聊天仍是固定 RAG，AUTO 也没有在同一轮里自主混合私有检索和公网搜索。

## 架构与一次请求

```mermaid
flowchart LR
    UI["Vue 3 页面"] --> HTTP["trigger：HTTP / SSE / 鉴权"]
    HTTP --> Chat["application：聊天编排与来源路由"]
    Chat --> KB["domain：固定 RAG"]
    Chat --> React["domain：ReAct 工具循环"]
    KB --> Recall["向量 + BM25 → RRF → 规则精排"]
    React --> Tools["联网搜索 / 受限记忆工具"]
    Recall --> Infra["infrastructure：数据库与外部服务适配"]
    Tools --> Infra
    Chat --> Save["消息、引用与会话状态持久化"]
```

三个后端模块分别为 `ray-agent-domain`、`ray-agent-application`、`ray-agent-runtime`（按领域规则 ← 用例编排 ← 外部接入与运行收敛）。

## 本地启动

在仓库根目录执行命令。需要 JDK 17+、Maven、PostgreSQL（启用 pgvector）和 RabbitMQ。只运行使用替身的单元测试时，不需要启动这些外部服务。

默认数据库为 `localhost:5432/ragdb`、用户 `postgres`；RabbitMQ 为 `localhost:5672`、用户 `rayagent`、虚拟主机 `/`，需预先创建对应用户并授权。数据库扩展与表结构见 [schema.sql](ray-agent-runtime/src/main/resources/schema.sql)。

1. 配置服务连接和应用密钥。以下占位值需要替换，仅保留在本地环境中。

```powershell
$env:PG_PASSWORD = '<数据库口令>'
$env:RABBITMQ_PASSWORD = '<RabbitMQ 口令>'
$env:APP_CRYPTO_SECRET = '<稳定保存的应用加密主密钥>'
$env:SILICONFLOW_API_KEY = '<Embedding 服务 Key>'
# 需要联网搜索时配置
$env:TAVILY_API_KEY = '<Tavily Key>'
```

2. 打包并启动。仓库已包含前端静态产物，首次运行可以直接启动 JAR（由于打包会排除 `application-local.yml`，手动运行 JAR 时需通过 `--spring.config.additional-location` 显式加载本地配置）：

```powershell
# 推荐：一键保活 WSL2 依赖、自检并启动（首次或改代码后可加 -Rebuild）
powershell -ExecutionPolicy Bypass -File scripts/start-local.ps1

# 或手动打包与启动
mvn clean package '-DskipTests'
java -jar ray-agent-runtime/target/ray-agent-runtime-1.0.0-SNAPSHOT.jar --spring.config.additional-location=file:ray-agent-runtime/src/main/resources/application-local.yml
```

3. 打开 `http://localhost:9090/`，通过注册或已有账号登录，在设置中填写文本生成模型的 Base URL、Key 和模型名。Embedding 与文本生成是两类配置。默认 Embedding 为 `BAAI/bge-m3`，当前向量列为 1024 维，更换模型需要同时核对向量维度与重建索引数据。

注册验证码需要配置 SMTP。演示账号脚本位于 [scripts/seed-demo.ps1](scripts/seed-demo.ps1)，只用于受控的本地演示环境。

### 常用配置

| 环境变量 | 用途 / 默认值 |
| --- | --- |
| `SPRING_DATASOURCE_URL` / `SPRING_DATASOURCE_USERNAME` / `PG_PASSWORD` | 覆盖数据库连接 |
| `RABBITMQ_HOST` / `RABBITMQ_PORT` / `RABBITMQ_USERNAME` / `RABBITMQ_PASSWORD` / `RABBITMQ_VHOST` | 消息队列连接 |
| `APP_CRYPTO_SECRET` | 用户模型 Key 的加密主密钥，未配置时不能保存新 Key |
| `SILICONFLOW_API_KEY` | 默认 Embedding 服务凭据 |
| `TAVILY_API_KEY` | 联网搜索凭据 |
| `MAIL_HOST` / `MAIL_PORT` / `MAIL_USERNAME` / `MAIL_PASSWORD` | 验证码邮件服务 |
| `KB_STORAGE_PATH` | 入库源文件目录，默认 `./data/kb-sources`，部署时需持久化并备份 |
| `AGENT_EXECUTION_MAX_MODEL_CALLS` | 每次执行最多 10 次模型调用 |
| `AGENT_EXECUTION_MAX_TOOL_CALLS` | 每次执行最多 6 次工具调用 |
| `AGENT_EXECUTION_TIMEOUT_SECONDS` | 从统一执行入口计时，默认 90 秒 |
| `LLM_ALLOWED_HOSTS` / `LLM_ALLOWED_PORTS` | 扩充模型服务出站地址与端口范围 |
| `LLM_ALLOW_PRIVATE_ENDPOINTS` | 默认 `false`，本地中转开发按需显式开启 |

默认单文件上限为 20MB，每用户文档上限为 20 篇。完整配置以 [application.yml](ray-agent-runtime/src/main/resources/application.yml) 为准。

本地覆盖模板为 [config/application-local.yml.template](config/application-local.yml.template)，环境模板为 [config/env.example.ps1](config/env.example.ps1)。本地配置已被 Git 忽略，应用 JAR 打包配置也排除 `application-local.yml`。运行打包后的 JAR 时建议通过环境变量或外部配置提供参数。Linux 生产部署参考见 [deploy/README.md](deploy/README.md)。

## 前端开发与打包

前端目录名为 `ray-agent-fronted`，独立使用 pnpm 构建，不属于 Maven 模块。

```powershell
Push-Location ray-agent-fronted
pnpm install --frozen-lockfile
pnpm dev
Pop-Location
```

开发地址为 `http://localhost:5173`，请求代理到 9090 后端。修改前端后，在前端目录执行以下命令，同步产物后重新打包 JAR。

```powershell
pnpm test
pnpm build:sync
```

## 验证与评测

```powershell
# 后端自动化测试，包含固定语料离线评测
mvn clean test '-Drag.eval=true' '-Drag.eval.split=all'

# ReAct 并发、超时与生命周期
mvn test '-Dtest=ReactLoopAgentUnitTest,ReactLoopAgentLifecycleTest' '-Dsurefire.failIfNoSpecifiedTests=false'

# 离线检索对照
./scripts/evaluation/run-rag-evaluation.ps1 -Split all
```

离线 RAG 数据集共 30 条问题，语义向量召回关闭、倒排索引由内存实现提供；另附 `CMRC 2018` 评测子集与消融脚本。运行方式与指标边界见 [评测说明](eval/rag/README.md) 与 [CMRC2018 评测说明](eval/rag/cmrc2018/README.md)。

## 项目入口与当前边界

- [前端说明](ray-agent-fronted/README.md)：前端目录结构、本地开发与单包构建同步。
- [部署指南](deploy/README.md)：PostgreSQL + pgvector、RabbitMQ、systemd 与 Nginx SSE 反代部署模板。
- [RAG 评测说明](eval/rag/README.md)：离线与实测评测数据集及复现方式。

项目以模块化单体交付，尚无大规模真实流量、高可用或生产容量的验证结论。语义召回依赖有效的 Embedding 配置，前端已支持单条回答的折叠式执行轨迹（路由、工具、耗时与请求 ID）展示。

## 致谢与开源协议

- **致谢**：本项目的 ReAct 执行循环与模块化领域分层设计，部分受到 Java Agent 社区架构实践（包括 `deepseek-harness-java` 等项目设计思路）的启发，在此致谢；全部业务代码均围绕个人知识库与 RAG 场景独立实现与重构。
- **代码协议**：本项目源代码采用 [MIT License](LICENSE) 开源。
- **评测数据声明**：`eval/rag/cmrc2018/` 目录包含从公开数据集 **CMRC 2018**（EMNLP 2019，`ymcui/cmrc2018` dev 集）抽取的评测子集，该目录数据单独遵循 **CC-BY-SA-4.0** 协议，使用与再分发请保留原数据集署名。
