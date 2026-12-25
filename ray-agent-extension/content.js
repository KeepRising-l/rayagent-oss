// RayAgent 划词浮标 + 零 iframe 原生 Shadow DOM 伴学与剪藏抽屉（兼容 Chrome / Microsoft Edge）
// 1. 不使用 iframe：彻底规避 GitHub 等站点的 CSP frame-src 拦截与跨帧竞态。
// 2. 兼容普通网页选区、GitHub 代码浏览页只读 textarea 与 Shadow DOM。
// 3. 支持私有知识库双层 RAG / ReAct 联网、Bearer Token 登录、一键剪藏选区/网页正文入库、触发后台复盘。
(() => {
  if (window.__rayAgentInjected) return;
  window.__rayAgentInjected = true;

  const host = document.createElement("div");
  host.id = "ray-agent-floating-host";
  host.style.cssText = "position:fixed;top:0;left:0;z-index:2147483647;";
  const shadow = host.attachShadow({ mode: "open" });

  const style = document.createElement("style");
  style.textContent = `
    :host {
      all: initial;
      font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", "PingFang SC", "Microsoft YaHei", sans-serif;
    }
    * { box-sizing: border-box; margin: 0; padding: 0; }
    .ray-pill {
      position: fixed;
      display: none;
      align-items: center;
      gap: 5px;
      padding: 6px 12px;
      border-radius: 999px;
      border: 1px solid rgba(217, 119, 87, 0.48);
      background: #FAF9F5;
      color: #1E1D1A;
      font-family: inherit;
      font-size: 12.5px;
      font-weight: 600;
      line-height: 1;
      cursor: pointer;
      user-select: none;
      box-shadow: 0 6px 18px rgba(30, 29, 26, 0.2), 0 1px 3px rgba(30, 29, 26, 0.08);
      transition: transform 0.12s ease, background 0.12s ease, border-color 0.12s ease;
    }
    .ray-pill:hover { background: #D97757; border-color: #D97757; color: #FFFFFF; transform: translateY(-1px); }
    .ray-dot { color: #D97757; font-size: 13px; }
    .ray-pill:hover .ray-dot { color: #FFFFFF; }

    .drawer {
      position: fixed; top: 12px; right: 12px; bottom: 12px; width: 430px; max-width: calc(100vw - 24px);
      background: #FAF9F5; color: #1E1D1A; border: 1px solid #D6D1C4; border-radius: 14px;
      box-shadow: 0 18px 50px rgba(30, 29, 26, 0.26); display: none; flex-direction: column;
      overflow: hidden; font-size: 13.5px; line-height: 1.62; text-align: left;
    }
    .drawer.open { display: flex; }

    .topbar {
      padding: 9px 10px; border-bottom: 1px solid #E5E1D6; background: #F4F2EA;
      display: flex; align-items: center; justify-content: space-between; gap: 6px; flex-shrink: 0;
    }
    .brand { display: flex; align-items: center; gap: 6px; font-weight: 600; font-size: 13px; white-space: nowrap; }
    .brand-mark {
      width: 21px; height: 21px; border-radius: 6px; background: #D97757; color: #FFFFFF;
      display: grid; place-items: center; font-size: 11.5px;
    }
    .status-dot { width: 7px; height: 7px; border-radius: 50%; background: #8E8A7E; cursor: pointer; }
    .status-dot.ok { background: #2E7D52; }
    .status-dot.err { background: #C44536; }
    .top-actions { display: flex; align-items: center; gap: 4px; flex-shrink: 0; }
    .btn-mini {
      height: 25px; padding: 0 7px; border-radius: 7px; border: 1px solid #D6D1C4;
      background: #FFFFFF; color: #5E5B52; font-family: inherit; font-size: 11.5px; cursor: pointer; white-space: nowrap;
    }
    .btn-mini:hover { border-color: #D97757; color: #1E1D1A; }
    .btn-mini.accent { background: rgba(217, 119, 87, 0.11); border-color: rgba(217, 119, 87, 0.32); color: #9C4326; }

    .mode-bar {
      padding: 6px 10px; border-bottom: 1px solid #E5E1D6; background: #F7F5EE;
      display: flex; align-items: center; justify-content: space-between; gap: 6px; flex-shrink: 0;
    }
    .seg-group { display: inline-flex; background: #EAE6DA; padding: 2px; border-radius: 8px; gap: 2px; }
    .seg-btn {
      border: none; background: transparent; color: #5E5B52; font-family: inherit;
      font-size: 11.5px; padding: 3px 9px; border-radius: 6px; cursor: pointer;
    }
    .seg-btn.active { background: #FFFFFF; color: #1E1D1A; font-weight: 600; box-shadow: 0 1px 2px rgba(0,0,0,0.08); }
    .tag-select {
      border: 1px solid #D6D1C4; border-radius: 6px; padding: 2px 6px;
      background: #FFFFFF; color: #5E5B52; font-size: 11.5px; max-width: 120px;
    }

    .panel-box {
      display: none; padding: 9px 10px; border-bottom: 1px solid #E5E1D6; background: #F7F5EE;
      flex-direction: column; gap: 7px; font-size: 12px; flex-shrink: 0;
    }
    .panel-box.open { display: flex; }
    .field-row { display: flex; align-items: center; gap: 6px; }
    .field-row label { width: 52px; color: #5E5B52; font-size: 11.5px; flex-shrink: 0; }
    .field-row input {
      flex: 1; border: 1px solid #D6D1C4; border-radius: 6px; padding: 4px 7px;
      background: #FFFFFF; color: #1E1D1A; font-size: 12px; outline: none;
    }
    .field-row input:focus { border-color: #D97757; }
    .auth-status { font-size: 11.5px; color: #5E5B52; display: flex; justify-content: space-between; align-items: center; }

    .toast-bar {
      display: none; padding: 6px 10px; font-size: 12px; background: rgba(217, 119, 87, 0.12);
      color: #9C4326; border-bottom: 1px solid rgba(217, 119, 87, 0.3); flex-shrink: 0;
    }
    .toast-bar.visible { display: block; }

    .chat-list { flex: 1; overflow-y: auto; padding: 14px 12px; display: flex; flex-direction: column; gap: 14px; }
    .empty-hint { margin-top: 8vh; text-align: center; color: #5E5B52; padding: 0 10px; }
    .empty-hint h2 { font-family: Georgia, "Noto Serif SC", serif; font-size: 17px; color: #1E1D1A; margin-bottom: 6px; }
    .empty-hint p { font-size: 12.5px; color: #8E8A7E; }

    .msg-user-wrap { display: flex; justify-content: flex-end; }
    .msg-user {
      max-width: 90%; background: #EFECE3; border: 1px solid #E5E1D6; border-radius: 14px 14px 4px 14px;
      padding: 9px 12px; font-size: 13px; white-space: pre-wrap; word-break: break-word;
    }
    .quote-box {
      border-left: 2px solid #D97757; background: rgba(255,255,255,0.75); padding: 4px 8px;
      margin-bottom: 6px; border-radius: 0 6px 6px 0; font-size: 11.8px; color: #5E5B52; max-height: 84px; overflow-y: auto;
    }
    .msg-ai { display: flex; flex-direction: column; gap: 7px; }
    .tool-stack { display: flex; flex-wrap: wrap; gap: 4px; }
    .tool-pill {
      display: inline-flex; align-items: center; gap: 6px; padding: 3px 8px; border-radius: 7px;
      background: #FFFFFF; border: 1px solid #E5E1D6; font-size: 11.5px; color: #5E5B52;
    }
    .tool-dot { width: 7px; height: 7px; border-radius: 50%; background: #D97757; }
    .tool-dot.done { background: #2E7D52; }
    .md-content { font-size: 13.5px; line-height: 1.66; word-break: break-word; }
    .md-content p { margin-bottom: 8px; }
    .md-content p:last-child { margin-bottom: 0; }
    .md-content h1, .md-content h2, .md-content h3 { font-family: Georgia, "Noto Serif SC", serif; margin: 10px 0 4px; }
    .md-content ul, .md-content ol { padding-left: 18px; margin: 4px 0 8px; }
    .md-content code { font-family: "JetBrains Mono", Consolas, monospace; font-size: 12px; background: #F3F0E7; padding: 1px 4px; border-radius: 4px; }
    .md-content pre { background: #1E1D1B; color: #F2EFE7; padding: 9px 11px; border-radius: 8px; overflow-x: auto; margin: 8px 0; font-size: 11.8px; }
    .md-content pre code { background: transparent; padding: 0; color: inherit; }

    .wiki-bar, .cited-bar { display: flex; flex-wrap: wrap; gap: 5px; }
    .wiki-chip {
      font-size: 11.5px; padding: 2px 8px; border-radius: 999px;
      background: rgba(46, 125, 82, 0.1); border: 1px solid rgba(46, 125, 82, 0.3); color: #1F5D3B; cursor: pointer;
    }
    .cited-card {
      width: 100%; border: 1px solid #E5E1D6; border-radius: 8px; background: #FFFFFF;
      padding: 6px 8px; font-size: 11.8px; color: #5E5B52;
    }
    .cited-card a { color: #9C4326; text-decoration: none; font-weight: 600; }
    .cited-card a:hover { text-decoration: underline; }
    .cited-snippet { margin-top: 3px; color: #8E8A7E; font-size: 11.3px; max-height: 54px; overflow: hidden; }
    .err-box { padding: 7px 10px; border-radius: 8px; background: rgba(196,69,54,0.1); color: #C44536; font-size: 12px; }
    .meta-footer { font-family: "JetBrains Mono", Consolas, monospace; font-size: 11px; color: #8E8A7E; }

    .composer-wrap { padding: 8px 10px 10px; border-top: 1px solid #E5E1D6; background: #FAF9F5; flex-shrink: 0; }
    .selection-card {
      display: none; margin-bottom: 8px; padding: 7px 9px; border-radius: 9px;
      background: #F4F1E8; border: 1px solid rgba(217, 119, 87, 0.3); font-size: 12px;
    }
    .selection-card.visible { display: block; }
    .selection-head { display: flex; justify-content: space-between; align-items: center; margin-bottom: 4px; color: #D97757; font-weight: 600; font-size: 11px; }
    .selection-text { color: #5E5B52; max-height: 70px; overflow-y: auto; white-space: pre-wrap; word-break: break-word; }
    .quick-chips { display: flex; flex-wrap: wrap; gap: 5px; margin-top: 6px; }
    .quick-chip {
      border: 1px solid #D6D1C4; background: #FFFFFF; color: #5E5B52;
      font-family: inherit; font-size: 11.5px; padding: 2px 8px; border-radius: 999px; cursor: pointer;
    }
    .quick-chip:hover { border-color: #D97757; color: #D97757; }
    .composer { background: #FFFFFF; border: 1px solid #D6D1C4; border-radius: 12px; padding: 8px 10px; }
    .composer:focus-within { border-color: #D97757; }
    .composer textarea {
      width: 100%; border: none; outline: none; resize: none; font-family: inherit;
      font-size: 13.5px; line-height: 1.5; max-height: 120px; background: transparent; color: #1E1D1A;
    }
    .composer-bar { margin-top: 6px; display: flex; justify-content: space-between; align-items: center; }
    .hint { font-size: 11px; color: #8E8A7E; }
    .send-btn {
      height: 28px; padding: 0 11px; border: none; border-radius: 7px;
      background: #D97757; color: #FFFFFF; font-family: inherit; font-size: 12.5px; font-weight: 500; cursor: pointer;
    }
    .send-btn:disabled { opacity: 0.5; cursor: not-allowed; }
    .stop-btn {
      display: none; height: 28px; padding: 0 9px; border-radius: 7px; border: 1px solid #D6D1C4;
      background: #FFFFFF; color: #1E1D1A; font-family: inherit; font-size: 12px; cursor: pointer;
    }
    .stop-btn.visible { display: inline-block; }
  `;

  const btn = document.createElement("button");
  btn.type = "button";
  btn.className = "ray-pill";
  btn.innerHTML = `<span class="ray-dot">✦</span><span>RayAgent</span>`;

  const drawer = document.createElement("aside");
  drawer.className = "drawer";
  drawer.innerHTML = `
    <header class="topbar">
      <div class="brand">
        <span class="brand-mark">✦</span>
        <span>RayAgent</span>
        <span class="status-dot" data-id="statusDot" title="点击检测后端与登录状态"></span>
      </div>
      <div class="top-actions">
        <button type="button" class="btn-mini" data-id="newBtn" title="开启新会话">+ 新会话</button>
        <button type="button" class="btn-mini" data-id="clipBtn" title="一键剪藏选区或网页正文入库">📥 剪藏</button>
        <button type="button" class="btn-mini accent" data-id="reviewBtn" title="触发后台异步复盘并进化 Wiki">⚡ 复盘</button>
        <button type="button" class="btn-mini" data-id="dashboardBtn" title="打开 RayAgent 工作台">↗</button>
        <button type="button" class="btn-mini" data-id="settingsBtn" title="后端地址与账号登录">⚙</button>
        <button type="button" class="btn-mini" data-id="closeBtn" title="关闭抽屉 (Esc)">✕</button>
      </div>
    </header>
    <div class="mode-bar">
      <div class="seg-group" data-id="modeGroup">
        <button type="button" class="seg-btn active" data-mode="agent">Agent 联网+库</button>
        <button type="button" class="seg-btn" data-mode="kb">知识库 RAG</button>
      </div>
      <select class="tag-select" data-id="scopeTagSelect" title="按知识库标签过滤">
        <option value="ALL">全部标签</option>
      </select>
    </div>
    <div class="panel-box" data-id="clipPanel">
      <div style="display:flex;justify-content:space-between;align-items:center;">
        <strong>📥 剪藏到 RayAgent 知识库</strong>
        <button type="button" class="btn-mini" data-id="closeClipBtn">✕</button>
      </div>
      <div class="field-row"><label>标题</label><input data-id="clipTitleInput" placeholder="自动识别网页标题" /></div>
      <div class="field-row"><label>标签</label><input data-id="clipTagInput" value="web-clip" placeholder="如 web-clip / redis / jvm" /></div>
      <div style="display:flex;gap:6px;flex-wrap:wrap;">
        <button type="button" class="btn-mini accent" data-id="clipSelectionBtn">剪藏选中内容</button>
        <button type="button" class="btn-mini accent" data-id="clipPageBtn">剪藏当前网页正文</button>
      </div>
    </div>
    <div class="panel-box" data-id="settingsBar">
      <div class="field-row"><label>API</label><input data-id="apiBaseInput" value="http://localhost:9090" /></div>
      <div class="field-row"><label>工作台</label><input data-id="webBaseInput" value="http://localhost:5173" /></div>
      <div class="field-row"><label>账号</label><input data-id="accountInput" placeholder="用户名或邮箱" /></div>
      <div class="field-row"><label>密码</label><input data-id="passwordInput" type="password" placeholder="密码（免登模式可留空）" /></div>
      <div class="auth-status">
        <span data-id="authStateText">未登录</span>
        <div style="display:flex;gap:5px;">
          <button type="button" class="btn-mini" data-id="logoutBtn" style="display:none;">退出</button>
          <button type="button" class="btn-mini accent" data-id="loginBtn">登录并保存</button>
          <button type="button" class="btn-mini" data-id="saveSettingsBtn">仅保存地址</button>
        </div>
      </div>
    </div>
    <div class="toast-bar" data-id="toastBar"></div>
    <main class="chat-list" data-id="chatList">
      <div class="empty-hint" data-id="emptyHint">
        <h2>划词伴学 · 网页剪藏 · 自进化 Wiki</h2>
        <p>已捕获的网页原文会显示在下方，可直接调私有混合 RAG 与联网 ReAct Agent，或点「📥 剪藏」存入知识库。</p>
      </div>
    </main>
    <footer class="composer-wrap">
      <div class="selection-card" data-id="selectionCard">
        <div class="selection-head">
          <span>已捕获划选原文</span>
          <button type="button" class="btn-mini" data-id="clearSelectionBtn" style="height:20px;">✕ 清除</button>
        </div>
        <div class="selection-text" data-id="selectionPreview"></div>
        <div class="quick-chips">
          <button type="button" class="quick-chip" data-q="查一下我知识库和历史 Wiki 里有没有相关内容，结合当前原文帮我讲透">查我知识库</button>
          <button type="button" class="quick-chip" data-q="用大白话讲透这段内容的核心原理和易错点">讲透原理</button>
          <button type="button" class="quick-chip" data-q="结合最新官方文档与实际工程场景举个实战例子">联网举实战例</button>
          <button type="button" class="quick-chip" data-q="翻译成中文并解释关键术语">翻译术语</button>
        </div>
      </div>
      <div class="composer">
        <textarea data-id="questionInput" rows="2" placeholder="输入问题直接提问或追问（Enter 发送）..."></textarea>
        <div class="composer-bar">
          <span class="hint" data-id="sessionHint">新会话</span>
          <div style="display:flex;gap:6px;">
            <button type="button" class="stop-btn" data-id="stopBtn">停止</button>
            <button type="button" class="send-btn" data-id="sendBtn">发送 ↑</button>
          </div>
        </div>
      </div>
    </footer>
  `;

  shadow.appendChild(style);
  shadow.appendChild(btn);
  shadow.appendChild(drawer);

  function ensureHostMounted() {
    if (!host.isConnected && document.documentElement) {
      document.documentElement.appendChild(host);
    }
  }
  ensureHostMounted();

  const q = (id) => drawer.querySelector(`[data-id="${id}"]`);
  const statusDot = q("statusDot");
  const modeGroup = q("modeGroup");
  const scopeTagSelect = q("scopeTagSelect");
  const clipPanel = q("clipPanel");
  const clipTitleInput = q("clipTitleInput");
  const clipTagInput = q("clipTagInput");
  const settingsBar = q("settingsBar");
  const apiBaseInput = q("apiBaseInput");
  const webBaseInput = q("webBaseInput");
  const accountInput = q("accountInput");
  const passwordInput = q("passwordInput");
  const authStateText = q("authStateText");
  const logoutBtn = q("logoutBtn");
  const toastBar = q("toastBar");
  const chatList = q("chatList");
  const emptyHint = q("emptyHint");
  const selectionCard = q("selectionCard");
  const selectionPreview = q("selectionPreview");
  const questionInput = q("questionInput");
  const sessionHint = q("sessionHint");
  const sendBtn = q("sendBtn");
  const stopBtn = q("stopBtn");

  const state = {
    apiBase: "http://localhost:9090",
    webBase: "http://localhost:5173",
    token: "",
    username: "",
    mode: "agent",
    scopeTag: "ALL",
    sessionId: null,
    selectedText: "",
    sourceUrl: "",
    streaming: false,
    ssePort: null,
    settingsLoaded: false,
  };

  let currentSelection = "";
  let mouseDownPos = null;
  let selectionTimer = null;
  let toastTimer = null;

  function isRuntimeAlive() {
    return typeof chrome !== "undefined" && Boolean(chrome.runtime && chrome.runtime.id);
  }

  function escapeHtml(str) {
    return String(str ?? "")
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;");
  }

  function renderMarkdown(raw) {
    if (!raw) return "";
    const blocks = [];
    let text = raw.replace(/```(\w*)\n?([\s\S]*?)```/g, (_, _lang, code) => {
      const idx = blocks.length;
      blocks.push(`<pre><code>${escapeHtml(code.trimEnd())}</code></pre>`);
      return `@@CB_${idx}@@`;
    });
    text = escapeHtml(text)
      .replace(/`([^`\n]+)`/g, "<code>$1</code>")
      .replace(/\*\*([^*]+)\*\*/g, "<strong>$1</strong>");
    const out = [];
    let inUl = false;
    let inOl = false;
    const close = () => {
      if (inUl) { out.push("</ul>"); inUl = false; }
      if (inOl) { out.push("</ol>"); inOl = false; }
    };
    for (const line of text.split("\n")) {
      const t = line.trim();
      if (!t) { close(); continue; }
      if (/^@@CB_\d+@@$/.test(t)) { close(); out.push(t); continue; }
      if (t.startsWith("### ")) { close(); out.push(`<h3>${t.slice(4)}</h3>`); continue; }
      if (t.startsWith("## "))  { close(); out.push(`<h2>${t.slice(3)}</h2>`); continue; }
      if (t.startsWith("# "))   { close(); out.push(`<h1>${t.slice(2)}</h1>`); continue; }
      if (/^[-*]\s+/.test(t)) {
        if (inOl) { out.push("</ol>"); inOl = false; }
        if (!inUl) { out.push("<ul>"); inUl = true; }
        out.push(`<li>${t.replace(/^[-*]\s+/, "")}</li>`);
        continue;
      }
      if (/^\d+\.\s+/.test(t)) {
        if (inUl) { out.push("</ul>"); inUl = false; }
        if (!inOl) { out.push("<ol>"); inOl = true; }
        out.push(`<li>${t.replace(/^\d+\.\s+/, "")}</li>`);
        continue;
      }
      close();
      out.push(`<p>${t}</p>`);
    }
    close();
    let html = out.join("");
    blocks.forEach((b, i) => {
      html = html.replace(`@@CB_${i}@@`, () => b);
    });
    return html;
  }

  function showToast(msg, durationMs = 3800) {
    toastBar.textContent = msg;
    toastBar.classList.add("visible");
    if (toastTimer) clearTimeout(toastTimer);
    if (durationMs > 0) {
      toastTimer = setTimeout(() => toastBar.classList.remove("visible"), durationMs);
    }
  }

  function authHeaders(extra = {}) {
    const headers = Object.assign({}, extra);
    if (state.token) headers.Authorization = `Bearer ${state.token}`;
    return headers;
  }

  function sendBgMessage(payload) {
    return new Promise((resolve) => {
      if (!isRuntimeAlive()) {
        resolve({ ok: false, error: "插件刚刚已更新，请按 F5 刷新当前网页后再试" });
        return;
      }
      try {
        chrome.runtime.sendMessage(payload, (resp) => {
          if (chrome.runtime.lastError) {
            resolve({ ok: false, error: chrome.runtime.lastError.message });
            return;
          }
          resolve(resp || { ok: false, error: "后台无响应" });
        });
      } catch (err) {
        resolve({ ok: false, error: err?.message || "插件通道不可用，请按 F5 刷新页面" });
      }
    });
  }

  function renderAuthStatus() {
    if (state.username) {
      authStateText.textContent = `已登录：${state.username}`;
      logoutBtn.style.display = "inline-block";
    } else if (state.token) {
      authStateText.textContent = "已配置 Token";
      logoutBtn.style.display = "inline-block";
    } else {
      authStateText.textContent = "未登录（免登调试模式可直接用）";
      logoutBtn.style.display = "none";
    }
  }

  async function loadSettingsOnce() {
    if (state.settingsLoaded || !isRuntimeAlive()) return;
    state.settingsLoaded = true;
    try {
      const saved = await chrome.storage.local.get(["apiBase", "webBase", "token", "username", "mode"]);
      if (saved?.apiBase) state.apiBase = String(saved.apiBase).replace(/\/$/, "");
      if (saved?.webBase) state.webBase = String(saved.webBase).replace(/\/$/, "");
      if (saved?.token) state.token = String(saved.token);
      if (saved?.username) state.username = String(saved.username);
      if (saved?.mode === "kb" || saved?.mode === "agent") state.mode = saved.mode;
      apiBaseInput.value = state.apiBase;
      webBaseInput.value = state.webBase;
      modeGroup.querySelectorAll(".seg-btn").forEach((b) => b.classList.toggle("active", b.dataset.mode === state.mode));
      renderAuthStatus();
    } catch {
      // ignore
    }
  }

  async function loadKbTags() {
    const resp = await sendBgMessage({
      type: "API_REQUEST",
      url: `${state.apiBase}/api/kb/tags`,
      method: "GET",
      headers: authHeaders(),
      timeoutMs: 5000,
    });
    if (!resp?.ok || !Array.isArray(resp?.data?.data)) return;
    const tags = resp.data.data;
    const prev = state.scopeTag;
    scopeTagSelect.innerHTML = `<option value="ALL">全部标签</option>`;
    for (const tag of tags) {
      if (!tag) continue;
      const opt = document.createElement("option");
      opt.value = tag;
      opt.textContent = tag;
      scopeTagSelect.appendChild(opt);
    }
    if (tags.includes(prev)) scopeTagSelect.value = prev;
    else state.scopeTag = "ALL";
  }

  async function checkBackendHealth(showFeedback = false) {
    if (!isRuntimeAlive()) {
      statusDot.className = "status-dot err";
      showToast("插件刚刚已重载，请按 F5 刷新当前网页即可恢复连接。", 0);
      return;
    }
    statusDot.className = "status-dot";
    const resp = await sendBgMessage({
      type: "API_REQUEST",
      url: `${state.apiBase}/api/auth/me`,
      method: "GET",
      headers: authHeaders(),
      timeoutMs: 4000,
    });
    if (resp?.ok && resp?.data?.code === 200) {
      const user = resp.data.data || {};
      state.username = user.username || user.email || (user.userId ? `用户#${user.userId}` : "");
      renderAuthStatus();
      statusDot.className = "status-dot ok";
      statusDot.title = `已连接：${state.apiBase}`;
      if (showFeedback) showToast(`后端连接正常 ✓（${state.username || state.apiBase}）`, 2200);
      loadKbTags();
    } else if (resp?.status === 401) {
      statusDot.className = "status-dot err";
      statusDot.title = "未登录，请点击 ⚙ 登录";
      if (showFeedback) showToast("后端在线但未登录，请点击 ⚙ 输入账号登录", 3500);
    } else {
      statusDot.className = "status-dot err";
      statusDot.title = `后端未连接：${state.apiBase}`;
      if (showFeedback) showToast(resp?.error || `无法连接 ${state.apiBase}`, 4000);
    }
  }

  function extractReadablePageText() {
    const candidates = [
      document.querySelector("article"),
      document.querySelector("main"),
      document.querySelector(".markdown-body"),
      document.querySelector("[role='main']"),
      document.body,
    ].filter(Boolean);
    const root = candidates[0] || document.body;
    const clone = root.cloneNode(true);
    clone
      .querySelectorAll("script, style, noscript, iframe, nav, footer, aside, header, .sidebar, #ray-agent-floating-host")
      .forEach((el) => el.remove());
    const text = (clone.innerText || clone.textContent || "")
      .replace(/\n{3,}/g, "\n\n")
      .trim()
      .slice(0, 60000);
    return {
      ok: text.length > 0,
      title: document.title || window.location.hostname,
      url: window.location.href,
      text,
    };
  }

  function buildClipMarkdown(title, sourceUrl, bodyText, clipKind) {
    const safeTitle = (title || document.title || "网页剪藏").trim();
    const now = new Date().toISOString().replace("T", " ").slice(0, 19);
    return [
      `# ${safeTitle}`,
      "",
      `- **来源链接**：${sourceUrl || window.location.href}`,
      `- **剪藏方式**：${clipKind === "selection" ? "划选摘录" : "网页正文剪藏"}`,
      `- **剪藏时间**：${now}`,
      "",
      "---",
      "",
      bodyText.trim(),
      "",
    ].join("\n");
  }

  function sanitizeFileName(title) {
    const base = String(title || "web-clip")
      .replace(/[\\/:*?"<>|\r\n]+/g, "-")
      .replace(/\s+/g, "-")
      .replace(/-+/g, "-")
      .replace(/^-|-$/g, "")
      .slice(0, 60);
    return `${base || "web-clip"}.md`;
  }

  async function pollIngestionTask(taskId) {
    for (let i = 0; i < 20; i++) {
      await new Promise((r) => setTimeout(r, 1500));
      const resp = await sendBgMessage({
        type: "API_REQUEST",
        url: `${state.apiBase}/api/kb/ingestion-tasks/${encodeURIComponent(taskId)}`,
        method: "GET",
        headers: authHeaders(),
        timeoutMs: 6000,
      });
      const status = resp?.data?.data?.status;
      if (status === "SUCCEEDED") {
        showToast("剪藏已入库并触发 Wiki 编译 ✓", 4500);
        loadKbTags();
        return;
      }
      if (status === "FAILED") {
        showToast("异步入库失败：" + (resp?.data?.data?.errorMessage || "请查看后端日志"), 5000);
        return;
      }
    }
    showToast("已提交异步入库队列，后台处理中 ✓", 4000);
  }

  async function performClip(kind) {
    let title = clipTitleInput.value.trim() || document.title || "网页剪藏";
    let bodyText = "";
    if (kind === "selection") {
      bodyText = (state.selectedText || currentSelection || readSelectedText(document.activeElement)).trim();
      if (!bodyText) {
        showToast("未检测到划选内容，请先划选文本或点「剪藏当前网页正文」", 3800);
        return;
      }
    } else {
      const extracted = extractReadablePageText();
      if (!extracted.ok) {
        showToast("未能提取到有效网页正文", 3500);
        return;
      }
      bodyText = extracted.text;
    }

    const tag = clipTagInput.value.trim() || "web-clip";
    const md = buildClipMarkdown(title, window.location.href, bodyText, kind);
    const fileName = sanitizeFileName(title);
    showToast(`正在上传《${title.slice(0, 24)}》到知识库...`, 0);

    const resp = await sendBgMessage({
      type: "CLIP_UPLOAD",
      url: `${state.apiBase}/api/kb/upload`,
      headers: authHeaders(),
      fileName,
      fileContent: md,
      tag,
      overwrite: true,
      timeoutMs: 30000,
    });
    if (!resp?.ok || resp?.data?.code !== 200) {
      if (resp?.status === 401) settingsBar.classList.add("open");
      showToast("剪藏失败：" + (resp?.data?.message || resp?.error || `HTTP ${resp?.status}`), 4500);
      return;
    }
    clipPanel.classList.remove("open");
    const taskId = resp.data.data?.taskId;
    showToast(`已提交异步入库（标签：${tag}），正在切片向量化...`, 0);
    if (taskId) pollIngestionTask(taskId);
  }

  function abortCurrentStream() {
    if (state.ssePort) {
      try {
        state.ssePort.postMessage({ type: "ABORT" });
        state.ssePort.disconnect();
      } catch {}
      state.ssePort = null;
    }
    state.streaming = false;
    sendBtn.disabled = false;
    stopBtn.classList.remove("visible");
  }

  function clearSelection() {
    state.selectedText = "";
    state.sourceUrl = "";
    selectionPreview.textContent = "";
    selectionCard.classList.remove("visible");
  }

  function applySelection(payload) {
    if (!payload || !payload.selectedText) return;
    if (state.streaming) abortCurrentStream();
    state.sessionId = null;
    state.selectedText = payload.selectedText;
    state.sourceUrl = payload.sourceUrl || window.location.href;
    selectionPreview.textContent = state.selectedText;
    selectionCard.classList.add("visible");
    sessionHint.textContent = "新划词会话";
  }

  function openDrawer(payload) {
    ensureHostMounted();
    if (payload && payload.selectedText) applySelection(payload);
    drawer.classList.add("open");
    loadSettingsOnce().then(() => checkBackendHealth(false));
    setTimeout(() => questionInput.focus(), 20);
  }

  function closeDrawer() {
    drawer.classList.remove("open");
  }

  function hideBtn() {
    btn.style.display = "none";
  }

  function appendUserBubble(question, selected) {
    if (emptyHint.parentNode === chatList) chatList.removeChild(emptyHint);
    const wrap = document.createElement("div");
    wrap.className = "msg-user-wrap";
    const quote = selected ? `<div class="quote-box">${escapeHtml(selected)}</div>` : "";
    wrap.innerHTML = `<div class="msg-user">${quote}${escapeHtml(question)}</div>`;
    chatList.appendChild(wrap);
    chatList.scrollTop = chatList.scrollHeight;
  }

  function appendAssistantBlock() {
    const wrap = document.createElement("div");
    wrap.className = "msg-ai";
    wrap.innerHTML = `
      <div class="tool-stack"></div>
      <div class="md-content"></div>
      <div class="wiki-bar"></div>
      <div class="cited-bar"></div>
      <div class="err-box" style="display:none;"></div>
      <div class="meta-footer"></div>
    `;
    chatList.appendChild(wrap);
    const toolStack = wrap.querySelector(".tool-stack");
    const mdEl = wrap.querySelector(".md-content");
    const wikiEl = wrap.querySelector(".wiki-bar");
    const citedEl = wrap.querySelector(".cited-bar");
    const errEl = wrap.querySelector(".err-box");
    const footerEl = wrap.querySelector(".meta-footer");
    const toolMap = new Map();
    let fullText = "";

    return {
      appendDelta(piece) {
        fullText += piece;
        mdEl.innerHTML = renderMarkdown(fullText);
        chatList.scrollTop = chatList.scrollHeight;
      },
      setStatus(status) {
        const labelMap = { thinking: "思考中...", retrieving: "双层混合检索中...", generating: "生成回答中..." };
        if (labelMap[status]) footerEl.textContent = labelMap[status];
      },
      addTool(toolName) {
        if (toolMap.has(toolName)) return;
        const pill = document.createElement("div");
        pill.className = "tool-pill";
        pill.innerHTML = `<span class="tool-dot"></span><code>${escapeHtml(toolName)}</code>`;
        toolStack.appendChild(pill);
        toolMap.set(toolName, pill);
        chatList.scrollTop = chatList.scrollHeight;
      },
      markToolsDone() {
        toolMap.forEach((pill) => pill.querySelector(".tool-dot")?.classList.add("done"));
      },
      showWikiHits(hits) {
        if (!Array.isArray(hits) || !hits.length) return;
        wikiEl.innerHTML = hits
          .map(
            (w) =>
              `<button type="button" class="wiki-chip" data-title="${escapeHtml(w.title)}">📚 ${escapeHtml(
                w.title
              )}${w.askCount ? ` · 已问 ${w.askCount} 次` : ""}</button>`
          )
          .join("");
        wikiEl.querySelectorAll(".wiki-chip").forEach((chip) => {
          chip.addEventListener("click", () => {
            sendChat(`结合我的自进化 Wiki《${chip.dataset.title}》，帮我把这个问题和历史盲区串起来讲透`);
          });
        });
        chatList.scrollTop = chatList.scrollHeight;
      },
      showCitations(citations) {
        if (!Array.isArray(citations) || !citations.length) return;
        citedEl.innerHTML = citations
          .map((c, idx) => {
            const num = c.index || idx + 1;
            const title = escapeHtml(c.title || `参考资料 ${num}`);
            const head = c.url
              ? `<a href="${escapeHtml(c.url)}" target="_blank" rel="noopener">[${num}] ${title} ↗</a>`
              : `<strong>[${num}] ${title}</strong>`;
            const snippet = c.content ? `<div class="cited-snippet">${escapeHtml(c.content.slice(0, 140))}</div>` : "";
            return `<div class="cited-card">${head}${snippet}</div>`;
          })
          .join("");
        chatList.scrollTop = chatList.scrollHeight;
      },
      showError(msg) {
        errEl.style.display = "block";
        errEl.textContent = msg;
        chatList.scrollTop = chatList.scrollHeight;
      },
      setFooter(text) {
        footerEl.textContent = text;
      },
      hasText() {
        return fullText.length > 0;
      },
    };
  }

  function handleRayAgentFrame(frame, view) {
    const dataLines = [];
    for (const line of frame.split(/\r?\n/)) {
      if (line.startsWith("data:")) dataLines.push(line.slice(5).trim());
    }
    if (!dataLines.length) return null;
    let payload;
    try {
      payload = JSON.parse(dataLines.join("\n"));
    } catch {
      return null;
    }
    if (payload.session_id) {
      state.sessionId = String(payload.session_id);
      sessionHint.textContent = `${state.mode === "kb" ? "知识库" : "Agent"} #${state.sessionId}`;
      statusDot.className = "status-dot ok";
    }
    if (payload.status) view.setStatus(payload.status);
    if (payload.tool_call) view.addTool(payload.tool_call);
    if (payload.content) view.appendDelta(payload.content);
    if (payload.wiki_hits) view.showWikiHits(payload.wiki_hits);
    if (payload.citations) view.showCitations(payload.citations);
    if (payload.miss) view.setFooter("知识库未命中 · 已记入知识缺口待进化");
    if (payload.error) {
      view.showError(payload.error);
      return "error";
    }
    if (payload.done) {
      view.markToolsDone();
      if (!payload.miss) view.setFooter(`已完成 · ${state.mode === "kb" ? "双层混合 RAG" : "ReAct Agent"}`);
      return "done";
    }
    return "data";
  }

  function sendChat(overrideQuestion) {
    if (state.streaming) return;
    const question = (overrideQuestion ?? questionInput.value).trim();
    if (!question) return;

    const isFirst = state.sessionId === null;
    const attached = isFirst ? state.selectedText : "";
    const url = isFirst ? state.sourceUrl : "";

    appendUserBubble(question, attached);
    questionInput.value = "";
    if (isFirst) clearSelection();

    const view = appendAssistantBlock();
    if (!isRuntimeAlive()) {
      view.showError("插件刚刚已重载，请按 F5 刷新当前网页后再提问。");
      return;
    }

    state.streaming = true;
    sendBtn.disabled = true;
    stopBtn.classList.add("visible");

    let gotDone = false;
    let gotError = false;
    let finalized = false;

    const finish = () => {
      if (finalized) return;
      finalized = true;
      state.streaming = false;
      state.ssePort = null;
      sendBtn.disabled = false;
      stopBtn.classList.remove("visible");
    };

    let port;
    try {
      port = chrome.runtime.connect({ name: "rayagent-sse" });
    } catch (err) {
      view.showError(err?.message || "插件通道已断开，请按 F5 刷新网页后重试");
      finish();
      return;
    }

    state.ssePort = port;
    port.onMessage.addListener((msg) => {
      if (!msg) return;
      if (msg.type === "FRAME") {
        const ev = handleRayAgentFrame(msg.frame, view);
        if (ev === "done") gotDone = true;
        if (ev === "error") gotError = true;
      } else if (msg.type === "END") {
        if (!gotDone && !gotError && !view.hasText()) {
          view.showError("后端连接已结束但未返回内容，请检查后端日志");
        }
        try { port.disconnect(); } catch {}
        finish();
      } else if (msg.type === "ABORTED") {
        view.setFooter("已停止生成");
        try { port.disconnect(); } catch {}
        finish();
      } else if (msg.type === "ERROR") {
        gotError = true;
        view.showError(msg.message || "连接后端失败");
        statusDot.className = "status-dot err";
        if (msg.status === 401) settingsBar.classList.add("open");
        try { port.disconnect(); } catch {}
        finish();
      }
    });
    port.onDisconnect.addListener(() => {
      if (!finalized && !gotDone && !gotError) view.setFooter("连接已断开");
      finish();
    });

    port.postMessage({
      type: "START",
      url: `${state.apiBase}/api/chat/stream`,
      headers: authHeaders({ "Content-Type": "application/json" }),
      body: JSON.stringify({
        sessionId: state.sessionId,
        mode: state.mode,
        scopeTag: state.scopeTag,
        sourceChannel: "EXTENSION",
        selectedText: attached || null,
        sourceUrl: url || null,
        message: question,
      }),
    });
  }

  for (const evt of ["keydown", "keypress", "keyup"]) {
    drawer.addEventListener(evt, (e) => {
      if (e.key !== "Escape") e.stopPropagation();
    });
  }

  modeGroup.querySelectorAll(".seg-btn").forEach((b) => {
    b.addEventListener("click", () => {
      state.mode = b.dataset.mode;
      modeGroup.querySelectorAll(".seg-btn").forEach((x) => x.classList.toggle("active", x === b));
      if (isRuntimeAlive()) chrome.storage.local.set({ mode: state.mode }).catch(() => {});
    });
  });
  scopeTagSelect.addEventListener("change", () => {
    state.scopeTag = scopeTagSelect.value || "ALL";
  });
  q("closeBtn").addEventListener("click", closeDrawer);
  q("newBtn").addEventListener("click", () => {
    if (state.streaming) abortCurrentStream();
    state.sessionId = null;
    clearSelection();
    chatList.innerHTML = "";
    chatList.appendChild(emptyHint);
    sessionHint.textContent = "新会话";
    questionInput.focus();
  });
  q("clipBtn").addEventListener("click", () => {
    clipTitleInput.value = document.title || "";
    clipPanel.classList.toggle("open");
    settingsBar.classList.remove("open");
  });
  q("closeClipBtn").addEventListener("click", () => clipPanel.classList.remove("open"));
  q("clipSelectionBtn").addEventListener("click", () => performClip("selection"));
  q("clipPageBtn").addEventListener("click", () => performClip("page"));
  q("reviewBtn").addEventListener("click", async () => {
    showToast("正在提交后台异步复盘与 Wiki 进化任务...", 0);
    const resp = await sendBgMessage({
      type: "API_REQUEST",
      url: `${state.apiBase}/api/evolution/review/trigger`,
      method: "POST",
      headers: authHeaders({ "Content-Type": "application/json" }),
      body: JSON.stringify({}),
      timeoutMs: 12000,
    });
    if (!resp?.ok || resp?.data?.code !== 200) {
      if (resp?.status === 401) settingsBar.classList.add("open");
      showToast("触发复盘失败：" + (resp?.data?.message || resp?.error || `HTTP ${resp?.status}`), 4500);
      return;
    }
    showToast("复盘任务已入队，稍后可在工作台查看 Wiki 修订与日报 ✓", 4500);
  });
  q("dashboardBtn").addEventListener("click", async () => {
    const resp = await sendBgMessage({ type: "OPEN_TAB", url: state.webBase });
    if (!resp?.ok) window.open(state.webBase, "_blank");
  });
  q("settingsBtn").addEventListener("click", () => {
    settingsBar.classList.toggle("open");
    clipPanel.classList.remove("open");
  });
  q("saveSettingsBtn").addEventListener("click", async () => {
    state.apiBase = (apiBaseInput.value.trim() || "http://localhost:9090").replace(/\/$/, "");
    state.webBase = (webBaseInput.value.trim() || "http://localhost:5173").replace(/\/$/, "");
    if (isRuntimeAlive()) {
      await chrome.storage.local.set({ apiBase: state.apiBase, webBase: state.webBase }).catch(() => {});
    }
    settingsBar.classList.remove("open");
    showToast(`已保存：${state.apiBase}`, 2200);
    checkBackendHealth(false);
  });
  q("loginBtn").addEventListener("click", async () => {
    state.apiBase = (apiBaseInput.value.trim() || "http://localhost:9090").replace(/\/$/, "");
    state.webBase = (webBaseInput.value.trim() || "http://localhost:5173").replace(/\/$/, "");
    const account = accountInput.value.trim();
    const password = passwordInput.value;
    if (!account || !password) {
      showToast("请输入账号和密码（免登模式请点「仅保存地址」）", 3200);
      return;
    }
    showToast("正在登录 RayAgent...", 0);
    const resp = await sendBgMessage({
      type: "API_REQUEST",
      url: `${state.apiBase}/api/auth/login`,
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ account, password }),
      timeoutMs: 8000,
    });
    if (!resp?.ok || resp?.data?.code !== 200 || !resp?.data?.data?.token) {
      showToast("登录失败：" + (resp?.data?.message || resp?.error || `HTTP ${resp?.status}`), 4000);
      return;
    }
    const d = resp.data.data;
    state.token = d.token;
    state.username = d.username || d.email || account;
    passwordInput.value = "";
    if (isRuntimeAlive()) {
      await chrome.storage.local
        .set({ apiBase: state.apiBase, webBase: state.webBase, token: state.token, username: state.username })
        .catch(() => {});
    }
    renderAuthStatus();
    settingsBar.classList.remove("open");
    showToast(`登录成功 ✓ 欢迎 ${state.username}`, 2800);
    checkBackendHealth(false);
  });
  logoutBtn.addEventListener("click", async () => {
    if (state.token) {
      await sendBgMessage({
        type: "API_REQUEST",
        url: `${state.apiBase}/api/auth/logout`,
        method: "POST",
        headers: authHeaders(),
        timeoutMs: 4000,
      });
    }
    state.token = "";
    state.username = "";
    if (isRuntimeAlive()) await chrome.storage.local.remove(["token", "username"]).catch(() => {});
    renderAuthStatus();
    showToast("已退出登录", 2200);
    checkBackendHealth(false);
  });
  statusDot.addEventListener("click", () => checkBackendHealth(true));
  q("clearSelectionBtn").addEventListener("click", clearSelection);
  sendBtn.addEventListener("click", () => sendChat());
  stopBtn.addEventListener("click", abortCurrentStream);
  questionInput.addEventListener("keydown", (e) => {
    if (e.key === "Enter" && !e.shiftKey && !e.isComposing && e.keyCode !== 229) {
      e.preventDefault();
      sendChat();
    }
  });
  drawer.querySelectorAll(".quick-chip").forEach((chip) => {
    chip.addEventListener("click", () => sendChat(chip.dataset.q));
  });

  // ===== 选区识别逻辑（兼容普通网页、GitHub 只读代码视图、Shadow DOM） =====
  function asElement(node) {
    if (!node) return null;
    return node.nodeType === 1 ? node : node.parentElement || null;
  }
  function isReadOnlyTextControl(el) {
    if (!el || (el.tagName !== "TEXTAREA" && el.tagName !== "INPUT")) return false;
    return (
      Boolean(el.readOnly || el.disabled) ||
      el.getAttribute("aria-readonly") === "true" ||
      el.id === "read-only-cursor-text-area" ||
      el.dataset?.testid === "read-only-cursor-text-area"
    );
  }
  function isEditableTarget(node) {
    const el = asElement(node);
    if (!el) return false;
    if (el.tagName === "INPUT" || el.tagName === "TEXTAREA") return !isReadOnlyTextControl(el);
    if (el.isContentEditable) return true;
    return Boolean(el.closest?.('[contenteditable="true"], [contenteditable=""]'));
  }
  function readFromReadOnlyControl(el) {
    if (!isReadOnlyTextControl(el)) return "";
    const start = el.selectionStart;
    const end = el.selectionEnd;
    if (typeof start === "number" && typeof end === "number" && end > start) {
      return String(el.value || "").slice(start, end).trim();
    }
    return "";
  }
  function readSelectedText(eventTarget) {
    const sel = window.getSelection?.();
    const winText = sel ? sel.toString().trim() : "";
    if (winText.length >= 2) return winText;
    const targetEl = asElement(eventTarget);
    const fromTarget = readFromReadOnlyControl(targetEl);
    if (fromTarget.length >= 2) return fromTarget;
    const fromActive = readFromReadOnlyControl(document.activeElement);
    if (fromActive.length >= 2) return fromActive;
    if (
      targetEl?.closest?.(
        ".react-code-lines, .react-code-file-contents, .react-blob-print-hide, #read-only-cursor-text-area, [data-testid='read-only-cursor-text-area']"
      )
    ) {
      const ghArea =
        document.getElementById("read-only-cursor-text-area") ||
        document.querySelector('[data-testid="read-only-cursor-text-area"]');
      const fromGh = readFromReadOnlyControl(ghArea);
      if (fromGh.length >= 2) return fromGh;
    }
    if (targetEl?.shadowRoot && typeof targetEl.shadowRoot.getSelection === "function") {
      const shadowText = targetEl.shadowRoot.getSelection()?.toString().trim() || "";
      if (shadowText.length >= 2) return shadowText;
    }
    return "";
  }
  function computePillPosition(fallbackX, fallbackY) {
    let anchorX = fallbackX + 12;
    let anchorY = fallbackY + 14;
    let topFallback = fallbackY - 42;
    const sel = window.getSelection?.();
    if (sel && sel.rangeCount > 0 && sel.toString().trim().length >= 2) {
      const rect = sel.getRangeAt(0).getBoundingClientRect();
      if (rect && (rect.width > 0 || rect.height > 0)) {
        anchorX = Math.min(rect.right + 6, fallbackX + 16);
        anchorY = rect.bottom + 10;
        topFallback = rect.top - 42;
      }
    }
    let y = anchorY;
    if (y > window.innerHeight - 48) y = topFallback;
    const x = Math.min(window.innerWidth - 136, Math.max(12, anchorX));
    y = Math.min(window.innerHeight - 44, Math.max(12, y));
    return { x, y };
  }
  function scheduleSelectionCheck(target, clientX, clientY) {
    if (selectionTimer) clearTimeout(selectionTimer);
    selectionTimer = setTimeout(() => {
      const text = readSelectedText(target);
      if (text.length < 2) {
        hideBtn();
        return;
      }
      currentSelection = text.slice(0, 4000);
      ensureHostMounted();
      const { x, y } = computePillPosition(clientX, clientY);
      btn.style.left = `${x}px`;
      btn.style.top = `${y}px`;
      btn.style.display = "inline-flex";
    }, 45);
  }

  window.addEventListener("mousedown", (e) => {
    if (e.composedPath().includes(host)) return;
    hideBtn();
    mouseDownPos = e.button === 0 ? { x: e.clientX, y: e.clientY } : null;
  }, true);

  window.addEventListener("mouseup", (e) => {
    if (e.button !== 0) return;
    if (e.composedPath().includes(host)) return;
    if (isEditableTarget(e.target)) return;
    const dragDist = mouseDownPos ? Math.hypot(e.clientX - mouseDownPos.x, e.clientY - mouseDownPos.y) : 999;
    mouseDownPos = null;
    if (dragDist < 4 && e.detail < 2 && !e.shiftKey) return;
    scheduleSelectionCheck(e.target, e.clientX, e.clientY);
  }, true);

  window.addEventListener("keydown", (e) => {
    if (e.key === "Escape") {
      hideBtn();
      closeDrawer();
    }
  }, true);

  btn.addEventListener("mousedown", (e) => {
    e.preventDefault();
    e.stopPropagation();
  });
  btn.addEventListener("click", (e) => {
    e.preventDefault();
    e.stopPropagation();
    const textToSend = currentSelection || readSelectedText(document.activeElement);
    hideBtn();
    if (!textToSend) return;
    openDrawer({
      selectedText: textToSend,
      sourceUrl: window.location.href,
      pageTitle: document.title || "",
    });
  });

  if (isRuntimeAlive()) {
    chrome.runtime.onMessage.addListener((msg, _sender, sendResponse) => {
      if (!msg || typeof msg !== "object") return false;
      if (msg.type === "OPEN_DRAWER_WITH_SELECTION") {
        openDrawer(msg.payload || null);
      } else if (msg.type === "TOGGLE_DRAWER") {
        if (drawer.classList.contains("open")) closeDrawer();
        else openDrawer(null);
      } else if (msg.type === "OPEN_CLIP_DIALOG") {
        openDrawer(msg.payload?.selectedText ? msg.payload : null);
        clipTitleInput.value = msg.payload?.pageTitle || document.title || "";
        clipPanel.classList.add("open");
        settingsBar.classList.remove("open");
      } else if (msg.type === "EXTRACT_PAGE_CONTENT") {
        sendResponse(extractReadablePageText());
        return true;
      }
      return false;
    });
  }
})();
