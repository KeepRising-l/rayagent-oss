# RayAgent 云服务器部署指南

本目录提供 RayAgent 的 Linux 服务器部署模板（systemd + PostgreSQL / pgvector + RabbitMQ + Nginx）。

> **安全约定**：所有真实密钥、数据库口令与邮箱授权码均通过服务器环境变量文件 `/etc/ray-agent.env`（权限 `600`）或外部配置注入，**切勿提交到仓库**。

## 1. 环境准备

- **JDK 17+**
- **PostgreSQL 14+** 并安装 `pgvector` 扩展
- **RabbitMQ 3.12+**（用于知识库文档异步入库队列，默认 vhost `/`、用户 `rayagent`）
- **Nginx**（可选，推荐作为 80/443 反向代理并关闭 SSE 缓冲）

### 数据库初始化

```bash
sudo -u postgres psql -c "CREATE DATABASE ragdb;"
sudo -u postgres psql -d ragdb -c "CREATE EXTENSION IF NOT EXISTS vector;"
```

应用启动时会自动执行 `ray-agent-runtime/src/main/resources/schema.sql` 完成表结构与索引初始化。

### RabbitMQ 初始化

```bash
sudo rabbitmqctl add_user rayagent "<STRONG_RABBITMQ_PASSWORD>"
sudo rabbitmqctl set_permissions -p / rayagent ".*" ".*" ".*"
```

本机开发环境也可以直接使用 [compose.rabbitmq.yml](compose.rabbitmq.yml) 启动 RabbitMQ。

## 2. 配置环境变量

参考 [ray-agent.env.template](ray-agent.env.template) 创建 `/etc/ray-agent.env` 并收紧权限：

```bash
sudo cp deploy/ray-agent.env.template /etc/ray-agent.env
sudo chmod 600 /etc/ray-agent.env
sudo vi /etc/ray-agent.env
```

必配项包括：`PG_PASSWORD`、`RABBITMQ_PASSWORD`、`APP_CRYPTO_SECRET`（强随机字符串，用于加密存储用户自带模型 Key）、`SILICONFLOW_API_KEY`（向量化服务），以及按需配置的 `TAVILY_API_KEY` / `BOCHA_API_KEY` / `MAIL_*`。

> **注意**：env 文件中只填写明文值（如 `SILICONFLOW_API_KEY=sk-xxx`），不要把 Spring 占位符 `${...}` 写进 env 文件。

## 3. 构建与发布

在本地构建前端静态资源并打后端 Fat JAR：

```bash
# 1. 构建并同步前端产物到 ray-agent-runtime/src/main/resources/static/
cd ray-agent-fronted
pnpm install --frozen-lockfile
pnpm build:sync
cd ..

# 2. 打包后端可执行 JAR（已排除 application-local.yml）
mvn clean package -DskipTests
```

将产物 `ray-agent-runtime/target/ray-agent-runtime-1.0.0-SNAPSHOT.jar` 上传至服务器 `/opt/ray-agent/ray-agent-app.jar`。

## 4. 配置 systemd 服务

```bash
sudo cp deploy/ray-agent.service /etc/systemd/system/ray-agent.service
sudo systemctl daemon-reload
sudo systemctl enable --now ray-agent

# 查看状态与日志
sudo systemctl status ray-agent
sudo journalctl -u ray-agent -n 100 -f

# 健康检查
curl -s http://127.0.0.1:9090/actuator/health
```

## 5. Nginx 反向代理参考（支持 SSE 流式输出）

```nginx
server {
    listen 80;
    server_name your-domain.example.com;
    client_max_body_size 22m; # 与 spring.servlet.multipart 上限对齐

    location / {
        proxy_pass http://127.0.0.1:9090;
        proxy_http_version 1.1;
        proxy_buffering off;          # 必须关闭缓冲，确保 SSE 逐字流式返回
        proxy_cache off;
        proxy_set_header Connection "";
        chunked_transfer_encoding on;
        proxy_read_timeout 300s;
        proxy_set_header Host $host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
    }
}
```

> 若服务运行在可信 Nginx 反代之后且仅监听 `127.0.0.1:9090`，可在 `/etc/ray-agent.env` 设置 `AUTH_TRUST_FORWARDED_HEADERS=true`，确保登录限流按真实客户端 IP 统计。
