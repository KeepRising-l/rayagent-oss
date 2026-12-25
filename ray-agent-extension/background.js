// RayAgent Service Worker（兼容 Chrome / Microsoft Edge Manifest V3）
// 职责：管理原生侧边栏与右键菜单、统一代理后端 JSON / Multipart 上传 / SSE 流（彻底规避网页 CSP / CORS / Mixed Content / PNA）。

const nativePanels = new Set(); // { port, windowId }
let pendingNativeSelection = null;

function ensureSidePanelBehavior() {
  try {
    if (chrome.sidePanel?.setPanelBehavior) {
      chrome.sidePanel.setPanelBehavior({ openPanelOnActionClick: true }).catch(() => {});
    }
  } catch {
    // 忽略旧版内核不支持
  }
}

function registerContextMenus() {
  try {
    chrome.contextMenus.removeAll(() => {
      void chrome.runtime.lastError;
      chrome.contextMenus.create(
        {
          id: "rayagent-ask",
          title: "用 RayAgent 划词伴学解答",
          contexts: ["selection"],
        },
        () => void chrome.runtime.lastError
      );
      chrome.contextMenus.create(
        {
          id: "rayagent-clip-selection",
          title: "剪藏选中内容到 RayAgent 知识库",
          contexts: ["selection"],
        },
        () => void chrome.runtime.lastError
      );
      chrome.contextMenus.create(
        {
          id: "rayagent-clip-page",
          title: "剪藏当前网页正文到 RayAgent 知识库",
          contexts: ["page"],
        },
        () => void chrome.runtime.lastError
      );
    });
  } catch {
    // ignore
  }
}

function normalizeSelection(raw) {
  return {
    selectedText: String(raw?.selectedText || "").trim().slice(0, 4000),
    sourceUrl: String(raw?.sourceUrl || ""),
    pageTitle: String(raw?.pageTitle || ""),
    ts: Date.now(),
  };
}

function pushToNativePanel(payload, windowId) {
  for (const entry of nativePanels) {
    const windowMatched =
      typeof windowId !== "number" ||
      typeof entry.windowId !== "number" ||
      entry.windowId === windowId;
    if (!windowMatched) continue;
    try {
      entry.port.postMessage({ type: "SELECTION", payload });
      return true;
    } catch {
      nativePanels.delete(entry);
    }
  }
  return false;
}

function savePendingSelection(payload) {
  pendingNativeSelection = payload;
  return chrome.storage.local.set({ pendingSelection: payload }).catch(() => {});
}

function clearPendingSelection() {
  pendingNativeSelection = null;
  return chrome.storage.local.remove("pendingSelection").catch(() => {});
}

function openNativeSidePanelSync(tab) {
  if (!chrome.sidePanel?.open || !tab) {
    return Promise.reject(new Error("sidePanel.open unavailable"));
  }
  if (typeof tab.windowId === "number") {
    return chrome.sidePanel.open({ windowId: tab.windowId });
  }
  if (typeof tab.id === "number") {
    return chrome.sidePanel.open({ tabId: tab.id });
  }
  return Promise.reject(new Error("no tab or windowId"));
}

function sendToTab(tabId, message) {
  if (typeof tabId !== "number") return;
  try {
    chrome.tabs.sendMessage(tabId, message, () => {
      void chrome.runtime.lastError;
    });
  } catch {
    // 浏览器内置页不允许注入 content script
  }
}

ensureSidePanelBehavior();

chrome.runtime.onInstalled.addListener(() => {
  ensureSidePanelBehavior();
  registerContextMenus();
});

chrome.runtime.onStartup.addListener(() => {
  ensureSidePanelBehavior();
  registerContextMenus();
});

chrome.action.onClicked.addListener((tab) => {
  openNativeSidePanelSync(tab).catch(() => {
    sendToTab(tab?.id, { type: "TOGGLE_DRAWER" });
  });
});

chrome.contextMenus.onClicked.addListener((info, tab) => {
  if (info.menuItemId === "rayagent-clip-selection" && info.selectionText) {
    sendToTab(tab?.id, {
      type: "OPEN_CLIP_DIALOG",
      clipMode: "selection",
      payload: normalizeSelection({
        selectedText: info.selectionText,
        sourceUrl: info.pageUrl || tab?.url || "",
        pageTitle: tab?.title || "",
      }),
    });
    return;
  }

  if (info.menuItemId === "rayagent-clip-page") {
    sendToTab(tab?.id, {
      type: "OPEN_CLIP_DIALOG",
      clipMode: "page",
      payload: {
        sourceUrl: info.pageUrl || tab?.url || "",
        pageTitle: tab?.title || "",
      },
    });
    return;
  }

  if (info.menuItemId !== "rayagent-ask" || !info.selectionText) return;
  const payload = normalizeSelection({
    selectedText: info.selectionText,
    sourceUrl: info.pageUrl || tab?.url || "",
    pageTitle: tab?.title || "",
  });
  if (!payload.selectedText) return;

  const openPromise = openNativeSidePanelSync(tab);
  const pushed = pushToNativePanel(payload, tab?.windowId);
  if (!pushed) {
    savePendingSelection(payload);
  }
  openPromise.catch(() => {
    clearPendingSelection();
    sendToTab(tab?.id, { type: "OPEN_DRAWER_WITH_SELECTION", payload });
  });
});

chrome.runtime.onMessage.addListener((msg, _sender, sendResponse) => {
  if (!msg || typeof msg !== "object") return false;

  if (msg.type === "OPEN_TAB" && msg.url) {
    chrome.tabs.create({ url: String(msg.url) }, () => {
      void chrome.runtime.lastError;
      sendResponse({ ok: true });
    });
    return true;
  }

  if (msg.type === "API_REQUEST" && msg.url) {
    handleApiRequest(msg)
      .then((result) => sendResponse(result))
      .catch((err) => sendResponse({ ok: false, status: 0, error: err?.message || "请求失败" }));
    return true;
  }

  if (msg.type === "CLIP_UPLOAD" && msg.url) {
    handleClipUpload(msg)
      .then((result) => sendResponse(result))
      .catch((err) => sendResponse({ ok: false, status: 0, error: err?.message || "剪藏上传失败" }));
    return true;
  }

  if (msg.type === "EXTRACT_ACTIVE_TAB") {
    extractActiveTabContent()
      .then((result) => sendResponse(result))
      .catch((err) => sendResponse({ ok: false, error: err?.message || "提取当前页面失败" }));
    return true;
  }

  return false;
});

async function extractActiveTabContent() {
  const tabs = await chrome.tabs.query({ active: true, currentWindow: true });
  const tab = tabs?.[0];
  if (!tab || typeof tab.id !== "number") {
    return { ok: false, error: "未找到当前活动标签页" };
  }
  return new Promise((resolve) => {
    chrome.tabs.sendMessage(tab.id, { type: "EXTRACT_PAGE_CONTENT" }, (resp) => {
      if (chrome.runtime.lastError || !resp?.ok) {
        resolve({
          ok: false,
          error: chrome.runtime.lastError?.message || resp?.error || "当前页面不支持内容提取（如浏览器内置页）",
        });
        return;
      }
      resolve(resp);
    });
  });
}

async function handleApiRequest(msg) {
  const controller = new AbortController();
  const timeout = setTimeout(() => controller.abort(), msg.timeoutMs || 15000);
  try {
    const res = await fetch(msg.url, {
      method: msg.method || "GET",
      headers: msg.headers || {},
      body: msg.body ?? undefined,
      signal: controller.signal,
    });
    const text = await res.text();
    let data = null;
    try {
      data = text ? JSON.parse(text) : null;
    } catch {
      data = text;
    }
    return { ok: res.ok, status: res.status, data };
  } catch (err) {
    const isAbort = err?.name === "AbortError";
    return {
      ok: false,
      status: 0,
      error: isAbort
        ? "请求超时，请检查 RayAgent 后端服务状态"
        : `无法连接后端（${msg.url}），请确认 RayAgent 已启动`,
    };
  } finally {
    clearTimeout(timeout);
  }
}

async function handleClipUpload(msg) {
  const controller = new AbortController();
  const timeout = setTimeout(() => controller.abort(), msg.timeoutMs || 30000);
  try {
    const formData = new FormData();
    const safeName = String(msg.fileName || "web-clip.md").endsWith(".md")
      ? String(msg.fileName || "web-clip.md")
      : `${msg.fileName}.md`;
    const blob = new Blob([String(msg.fileContent || "")], { type: "text/markdown;charset=utf-8" });
    formData.append("file", blob, safeName);
    if (msg.tag) formData.append("tag", String(msg.tag));
    formData.append("overwrite", msg.overwrite ? "true" : "false");

    const headers = Object.assign({}, msg.headers || {});
    delete headers["Content-Type"];

    const res = await fetch(msg.url, {
      method: "POST",
      headers,
      body: formData,
      signal: controller.signal,
    });
    const text = await res.text();
    let data = null;
    try {
      data = text ? JSON.parse(text) : null;
    } catch {
      data = text;
    }
    return { ok: res.ok, status: res.status, data };
  } catch (err) {
    const isAbort = err?.name === "AbortError";
    return {
      ok: false,
      status: 0,
      error: isAbort ? "剪藏上传超时" : `剪藏上传失败（${msg.url}）`,
    };
  } finally {
    clearTimeout(timeout);
  }
}

chrome.runtime.onConnect.addListener((port) => {
  if (port.name === "rayagent-native-panel") {
    const entry = { port, windowId: null };
    nativePanels.add(entry);

    port.onMessage.addListener((msg) => {
      if (msg?.type === "HELLO") {
        if (typeof msg.windowId === "number") {
          entry.windowId = msg.windowId;
        }
        flushPendingSelectionToPort(port);
      }
    });

    port.onDisconnect.addListener(() => {
      nativePanels.delete(entry);
    });
    return;
  }

  if (port.name === "rayagent-sse") {
    handleSsePort(port);
  }
});

async function flushPendingSelectionToPort(port) {
  if (pendingNativeSelection) {
    const payload = pendingNativeSelection;
    clearPendingSelection();
    try {
      port.postMessage({ type: "SELECTION", payload });
      return;
    } catch {
      return;
    }
  }
  try {
    const saved = await chrome.storage.local.get("pendingSelection");
    if (saved?.pendingSelection?.selectedText) {
      await chrome.storage.local.remove("pendingSelection");
      port.postMessage({ type: "SELECTION", payload: saved.pendingSelection });
    }
  } catch {
    // ignore
  }
}

function handleSsePort(port) {
  let controller = null;
  let disconnected = false;

  const safePost = (msg) => {
    if (disconnected) return;
    try {
      port.postMessage(msg);
    } catch {
      disconnected = true;
    }
  };

  port.onDisconnect.addListener(() => {
    disconnected = true;
    controller?.abort();
  });

  port.onMessage.addListener(async (msg) => {
    if (!msg) return;
    if (msg.type === "ABORT") {
      controller?.abort();
      return;
    }
    if (msg.type !== "START") return;

    controller?.abort();
    controller = new AbortController();

    try {
      const res = await fetch(msg.url, {
        method: "POST",
        headers: msg.headers || {},
        body: msg.body,
        signal: controller.signal,
      });

      if (!res.ok) {
        let detail = "";
        try {
          detail = (await res.text()).slice(0, 220);
        } catch {
          // ignore
        }
        safePost({
          type: "ERROR",
          status: res.status,
          message:
            res.status === 401
              ? "未登录或登录已过期，请点击右上角 ⚙ 登录 RayAgent 账号"
              : `HTTP ${res.status}${detail ? `：${detail}` : "（请确认本地 RayAgent 后端已启动）"}`,
        });
        return;
      }

      if (!res.body) {
        safePost({ type: "ERROR", message: "后端未返回流式响应体" });
        return;
      }

      const reader = res.body.getReader();
      const decoder = new TextDecoder("utf-8");
      let buffer = "";

      const emitFrame = (frame) => {
        const trimmed = frame.trim();
        // 过滤 RayAgent 15 秒 SSE 保活心跳注释帧（: ping）
        if (!trimmed || trimmed.startsWith(":")) return;
        safePost({ type: "FRAME", frame: trimmed });
      };

      while (!disconnected) {
        const { value, done } = await reader.read();
        if (done) break;
        buffer += decoder.decode(value, { stream: true });
        const frames = buffer.split(/\r?\n\r?\n/);
        buffer = frames.pop() || "";
        for (const frame of frames) {
          emitFrame(frame);
        }
      }

      buffer += decoder.decode();
      if (!disconnected && buffer.trim()) {
        emitFrame(buffer);
      }
      safePost({ type: "END" });
    } catch (err) {
      if (err?.name === "AbortError") {
        safePost({ type: "ABORTED" });
      } else {
        safePost({
          type: "ERROR",
          message: `无法连接后端（${msg.url}），请确认本地 RayAgent 服务已启动`,
        });
      }
    }
  });
}
