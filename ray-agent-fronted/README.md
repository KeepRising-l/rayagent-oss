# ray-agent-fronted

RayAgent 的前端工程（Vue 3 + Vite + Pinia + Vue Router），与后端三个 Maven 模块（`ray-agent-domain`、`ray-agent-application`、`ray-agent-runtime`）平级，独立使用 pnpm 构建，产物同步到 `ray-agent-runtime/src/main/resources/static/` 实现单包交付。

## 技术选型

| 关注点 | 选择 | 说明 |
| --- | --- | --- |
| 框架 | Vue 3（`<script setup>`） | 组合式 API，轻量简洁 |
| 构建 | Vite | 秒级 HMR；产物输出至 `dist/` |
| 状态 | Pinia | `auth` / `ui` / `session` / `chat` / `kb` / `interview` / `admin` |
| 路由 | Vue Router（history 模式） | 路由守卫 + `meta.requiresAuth` / `meta.requiresAdmin` |
| 请求 | axios + 拦截器 | 统一拆 `Result` 信封、注入 `X-User-Token`、401 回登录 |
| 流式 | 原生 fetch + ReadableStream | 见 `src/api/chat.js` |
| 渲染 | marked + highlight.js | Markdown、代码高亮、安全过滤与沙箱预览 |
| UI | 全自研组件 | 基于 `src/styles/tokens.css` 统一深浅双主题令牌 |

后端接口字段以 `ray-agent-runtime/src/main/java/cn/ray/runtime/trigger/http/` 下的 Controller 为准。

## 本地开发

```bash
pnpm install --frozen-lockfile
pnpm dev          # http://localhost:5173，API 代理至 http://127.0.0.1:9090
```

## 测试与同步构建

```bash
pnpm test         # 运行前端自动化测试
pnpm build:sync   # 构建 dist/ 并同步至 ray-agent-runtime/src/main/resources/static/
```

> 仓库已包含构建后的静态产物，便于直接执行 `mvn clean package` 启动全栈；修改前端源码后请执行 `pnpm build:sync` 同步产物。

history 路由由后端 `SpaForwardController` 转发至 `index.html`，新增顶层前端路由时请同步更新后端转发白名单。

## 目录结构

```text
src/
├── api/            # 按模块拆分的接口声明；http.js 封装拦截器，chat.js 封装 SSE
├── components/
│   ├── ui/         # RayButton / RayInput / RayCheckbox / RayBrandMark / RayToastHost / RayPlaceholder
│   ├── auth/       # AuthShell / CaptchaField / PasswordStrength / AuthSpaceScene
│   └── chat/ kb/ interview/ admin/ session/ settings/
├── composables/    # useToast 等组合式函数
├── layouts/        # AppLayout / AdminLayout
├── router/         # 路由表与守卫
├── stores/         # Pinia store
├── styles/         # tokens.css / base.css
├── utils/          # 校验与工具函数
└── views/          # 页面级组件
```
