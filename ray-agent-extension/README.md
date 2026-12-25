# RayAgent Chrome / Edge 浏览器伴学与剪藏插件（MV3）

零打包原生 Manifest V3 扩展，同时兼容 **Google Chrome** 与 **Microsoft Edge**，提供：

1. **任意网页划词伴学**：选中代码/文档段落后 0ms 弹出 `✦ RayAgent` 浮标与零 `iframe` Shadow DOM 抽屉（兼容 GitHub 只读代码视图与 CSP 严格站点），支持切换 **Agent（联网+知识库+Wiki）** 与 **知识库（双层混合 RAG）**。
2. **原生浏览器侧边栏**：点击工具栏图标、按 **`Alt+Shift+S`**、或右键选中文本点 **「用 RayAgent 划词伴学解答」** 呼出。
3. **一键网页剪藏入库**：支持 **剪藏选中内容** 与 **剪藏当前网页正文**，自动打包 Markdown（含来源 URL、标题与标签）并提交 `POST /api/kb/upload` 走 RayAgent Outbox + RabbitMQ 异步入库，并轮询展示入库状态。
4. **一键触发后台复盘**：点击顶栏 **⚡ 复盘** 将未复盘会话投递后台异步复盘并进化 Wiki、更新顽固盲区与每日自测题。

## 安装步骤

1. 启动 RayAgent 后端（默认 `http://localhost:9090`）。
2. 打开 `chrome://extensions/`（Chrome）或 `edge://extensions/`（Edge），开启右上角/左侧 **开发者模式**。
3. 点击 **加载已解压的扩展程序**，选择本目录 `ray-agent-extension`。
4. 点开插件右上角 `⚙`，输入 RayAgent 账号密码点击 **登录并保存**（若本地调试配置了 `AUTH_TOKEN_REQUIRED=false`，直接点 **仅保存地址** 即可免登使用）。
