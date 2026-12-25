// RayAgent 侧边伴学与知识库助手前端（Chrome / Edge 原生 Side Panel）
// 所有网络请求、剪藏上传与 SSE 流均通过 background.js 代理，支持 Bearer Token 鉴权与断连秒停。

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
  pageTitle: "",
  streaming: false,
  ssePort: null,
};

const $ = (id) => document.getElementById(id);
const statusDot = $("statusDot");
const modeGroup = $("modeGroup");
const scopeTagSelect = $("scopeTagSelect");
const clipPanel = $("clipPanel");
const clipTitleInput = $("clipTitleInput");
const clipTagInput = $("clipTagInput");
const settingsBar = $("settingsBar");
const apiBaseInput = $("apiBaseInput");
const webBaseInput = $("webBaseInput");
const accountInput = $("accountInput");
const passwordInput = $("passwordInput");
const authStateText = $("authStateText");
const logoutBtn = $("logoutBtn");
const toastBar = $("toastBar");
const chatList = $("chatList");
const emptyHint = $("emptyHint");
const selectionCard = $("selectionCard");
const selectionPreview = $("selectionPreview");
const questionInput = $("questionInput");
const sessionHint = $("sessionHint");
const sendBtn = $("sendBtn");
const stopBtn = $("stopBtn");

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

let toastTimer = null;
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
  if (state.token) {
    headers.Authorization = `Bearer ${state.token}`;
  }
  return headers;
}

function sendBgMessage(payload) {
  return new Promise((resolve) => {
    try {
      chrome.runtime.sendMessage(payload, (resp) => {
        if (chrome.runtime.lastError) {
          resolve({ ok: false, error: chrome.runtime.lastError.message });
          return;
        }
        resolve(resp || { ok: false, error: "后台无响应" });
      });
    } catch (err) {
      resolve({ ok: false, error: err?.message || "插件通道不可用" });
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

async function checkBackendAndLoadTags(showFeedback = false) {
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
    statusDot.title = `已连接：${state.apiBase}（${state.username || "OK"}）`;
    if (showFeedback) showToast(`后端连接正常 ✓（${state.username || state.apiBase}）`, 2200);
    loadKbTags();
  } else if (resp?.status === 401) {
    statusDot.className = "status-dot err";
    statusDot.title = "未登录或登录已过期，请点击 ⚙ 登录";
    if (showFeedback) showToast("后端在线但未登录，请点击右上角 ⚙ 登录账号", 3500);
  } else {
    statusDot.className = "status-dot err";
    statusDot.title = `后端未连接：${state.apiBase}`;
    if (showFeedback) showToast(resp?.error || `无法连接 ${state.apiBase}`, 4000);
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

function abortCurrentStream() {
  if (state.ssePort) {
    try {
      state.ssePort.postMessage({ type: "ABORT" });
      state.ssePort.disconnect();
    } catch {
      // ignore
    }
    state.ssePort = null;
  }
  state.streaming = false;
  sendBtn.disabled = false;
  stopBtn.classList.remove("visible");
}

function applySelection(data) {
  if (!data || !data.selectedText) return;
  if (state.streaming) abortCurrentStream();
  state.sessionId = null;
  state.selectedText = data.selectedText;
  state.sourceUrl = data.sourceUrl || "";
  state.pageTitle = data.pageTitle || "";
  selectionPreview.textContent = state.selectedText;
  selectionCard.classList.add("visible");
  sessionHint.textContent = "新划词会话";
  questionInput.focus();
}

function clearSelection() {
  state.selectedText = "";
  state.sourceUrl = "";
  selectionPreview.textContent = "";
  selectionCard.classList.remove("visible");
}

function resetSession() {
  if (state.streaming) abortCurrentStream();
  state.sessionId = null;
  clearSelection();
  chatList.innerHTML = "";
  chatList.appendChild(emptyHint);
  sessionHint.textContent = "新会话";
  questionInput.focus();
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
      const labelMap = {
        thinking: "思考中...",
        retrieving: "双层混合检索中...",
        generating: "生成回答中...",
      };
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
      toolMap.forEach((pill) => {
        const dot = pill.querySelector(".tool-dot");
        if (dot) dot.classList.add("done");
      });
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
  if (payload.status) {
    view.setStatus(payload.status);
  }
  if (payload.tool_call) {
    view.addTool(payload.tool_call);
  }
  if (payload.content) {
    view.appendDelta(payload.content);
  }
  if (payload.wiki_hits) {
    view.showWikiHits(payload.wiki_hits);
  }
  if (payload.citations) {
    view.showCitations(payload.citations);
  }
  if (payload.miss) {
    view.setFooter("知识库未命中 · 已记入知识缺口待进化");
  }
  if (payload.error) {
    view.showError(payload.error);
    return "error";
  }
  if (payload.done) {
    view.markToolsDone();
    if (!payload.miss) {
      view.setFooter(`已完成 · ${state.mode === "kb" ? "双层混合 RAG" : "ReAct Agent"}`);
    }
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
    view.showError(err?.message || "插件通道断开，请重试");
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
    if (!finalized && !gotDone && !gotError) {
      view.setFooter("连接已断开");
    }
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

function buildClipMarkdown(title, sourceUrl, bodyText, clipKind) {
  const safeTitle = (title || "网页剪藏").trim();
  const now = new Date().toISOString().replace("T", " ").slice(0, 19);
  const lines = [
    `# ${safeTitle}`,
    "",
    `- **来源链接**：${sourceUrl || "浏览器本地页面"}`,
    `- **剪藏方式**：${clipKind === "selection" ? "划选摘录" : "网页正文剪藏"}`,
    `- **剪藏时间**：${now}`,
    "",
    "---",
    "",
    bodyText.trim(),
    "",
  ];
  return lines.join("\n");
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
      showToast("剪藏已成功向量化入库并触发 Wiki 编译 ✓", 4500);
      loadKbTags();
      return;
    }
    if (status === "FAILED") {
      showToast("异步入库失败：" + (resp?.data?.data?.errorMessage || "请查看后端日志"), 5000);
      return;
    }
  }
  showToast("已提交异步入库队列，后台处理中（稍后可在工作台查看）", 4000);
}

async function performClip(kind) {
  let title = clipTitleInput.value.trim();
  let sourceUrl = state.sourceUrl;
  let bodyText = "";

  if (kind === "selection") {
    bodyText = state.selectedText.trim();
    if (!bodyText) {
      showToast("当前没有已捕获的划选文本，请先在网页划选文字或点「剪藏当前网页正文」", 4000);
      return;
    }
    if (!title) title = state.pageTitle || bodyText.slice(0, 32);
  } else {
    showToast("正在提取当前网页正文...", 0);
    const extracted = await sendBgMessage({ type: "EXTRACT_ACTIVE_TAB" });
    if (!extracted?.ok || !extracted.text) {
      showToast(extracted?.error || "无法提取当前网页正文", 4000);
      return;
    }
    bodyText = extracted.text;
    sourceUrl = extracted.url || sourceUrl;
    if (!title) title = extracted.title || "网页正文剪藏";
  }

  const tag = clipTagInput.value.trim() || "web-clip";
  const md = buildClipMarkdown(title, sourceUrl, bodyText, kind);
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
  if (taskId) {
    pollIngestionTask(taskId);
  }
}

async function triggerReview() {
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
  const task = resp.data.data || {};
  showToast(`复盘任务已入队（${task.status || "PENDING"}），稍后可在工作台查看 Wiki 修订与日报 ✓`, 4500);
}

async function requestRemoteHostPermission(baseUrl) {
  try {
    const parsed = new URL(baseUrl);
    const isLocal = parsed.hostname === "localhost" || parsed.hostname === "127.0.0.1";
    if (!isLocal && chrome.permissions?.request) {
      const granted = await chrome.permissions.request({ origins: [`${parsed.origin}/*`] });
      if (!granted) {
        showToast("未授予该域名访问权限，请允许后重试", 3500);
        return false;
      }
    }
    return true;
  } catch {
    showToast("API 地址格式不正确，例如 http://localhost:9090", 3500);
    return false;
  }
}

async function saveAddressesOnly() {
  const nextApi = (apiBaseInput.value.trim() || "http://localhost:9090").replace(/\/$/, "");
  const nextWeb = (webBaseInput.value.trim() || "http://localhost:5173").replace(/\/$/, "");
  if (!(await requestRemoteHostPermission(nextApi))) return false;
  state.apiBase = nextApi;
  state.webBase = nextWeb;
  await chrome.storage.local.set({ apiBase: state.apiBase, webBase: state.webBase });
  return true;
}

async function loginAndSave() {
  if (!(await saveAddressesOnly())) return;
  const account = accountInput.value.trim();
  const password = passwordInput.value;
  if (!account || !password) {
    showToast("请输入账号和密码（若后端免登可直接点「仅保存地址」）", 3500);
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
  await chrome.storage.local.set({ token: state.token, username: state.username });
  renderAuthStatus();
  settingsBar.classList.remove("open");
  showToast(`登录成功 ✓ 欢迎 ${state.username}`, 2800);
  checkBackendAndLoadTags(false);
}

async function logout() {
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
  await chrome.storage.local.remove(["token", "username"]);
  renderAuthStatus();
  showToast("已退出登录", 2200);
  checkBackendAndLoadTags(false);
}

async function loadSettings() {
  const saved = await chrome.storage.local.get(["apiBase", "webBase", "token", "username", "mode"]);
  if (saved.apiBase) state.apiBase = String(saved.apiBase).replace(/\/$/, "");
  if (saved.webBase) state.webBase = String(saved.webBase).replace(/\/$/, "");
  if (saved.token) state.token = String(saved.token);
  if (saved.username) state.username = String(saved.username);
  if (saved.mode === "kb" || saved.mode === "agent") state.mode = saved.mode;

  apiBaseInput.value = state.apiBase;
  webBaseInput.value = state.webBase;
  modeGroup.querySelectorAll(".seg-btn").forEach((b) => {
    b.classList.toggle("active", b.dataset.mode === state.mode);
  });
  renderAuthStatus();
}

async function initNativeChannel() {
  let windowId = null;
  try {
    const win = await chrome.windows.getCurrent();
    if (typeof win?.id === "number") windowId = win.id;
  } catch {
    // ignore
  }
  const nativePort = chrome.runtime.connect({ name: "rayagent-native-panel" });
  nativePort.onMessage.addListener((msg) => {
    if (msg?.type === "SELECTION" && msg.payload) {
      applySelection(msg.payload);
    }
  });
  nativePort.postMessage({ type: "HELLO", windowId });
}

// 事件绑定
modeGroup.querySelectorAll(".seg-btn").forEach((btn) => {
  btn.addEventListener("click", () => {
    state.mode = btn.dataset.mode;
    modeGroup.querySelectorAll(".seg-btn").forEach((b) => b.classList.toggle("active", b === btn));
    chrome.storage.local.set({ mode: state.mode }).catch(() => {});
  });
});
scopeTagSelect.addEventListener("change", () => {
  state.scopeTag = scopeTagSelect.value || "ALL";
});
$("newBtn").addEventListener("click", resetSession);
$("clipBtn").addEventListener("click", () => {
  clipTitleInput.value = state.pageTitle || "";
  clipPanel.classList.toggle("open");
  settingsBar.classList.remove("open");
});
$("closeClipBtn").addEventListener("click", () => clipPanel.classList.remove("open"));
$("clipSelectionBtn").addEventListener("click", () => performClip("selection"));
$("clipPageBtn").addEventListener("click", () => performClip("page"));
$("reviewBtn").addEventListener("click", triggerReview);
$("dashboardBtn").addEventListener("click", async () => {
  const resp = await sendBgMessage({ type: "OPEN_TAB", url: state.webBase });
  if (!resp?.ok) window.open(state.webBase, "_blank");
});
$("settingsBtn").addEventListener("click", () => {
  settingsBar.classList.toggle("open");
  clipPanel.classList.remove("open");
});
$("loginBtn").addEventListener("click", loginAndSave);
$("logoutBtn").addEventListener("click", logout);
$("saveSettingsBtn").addEventListener("click", async () => {
  if (!(await saveAddressesOnly())) return;
  settingsBar.classList.remove("open");
  showToast(`已保存：${state.apiBase}`, 2200);
  checkBackendAndLoadTags(false);
});
statusDot.addEventListener("click", () => checkBackendAndLoadTags(true));
$("clearSelectionBtn").addEventListener("click", clearSelection);
sendBtn.addEventListener("click", () => sendChat());
stopBtn.addEventListener("click", abortCurrentStream);

questionInput.addEventListener("keydown", (e) => {
  if (e.key === "Enter" && !e.shiftKey && !e.isComposing && e.keyCode !== 229) {
    e.preventDefault();
    sendChat();
  }
});

document.querySelectorAll(".quick-chip").forEach((chip) => {
  chip.addEventListener("click", () => sendChat(chip.dataset.q));
});

(async () => {
  await loadSettings();
  await initNativeChannel();
  checkBackendAndLoadTags(false);
})();
