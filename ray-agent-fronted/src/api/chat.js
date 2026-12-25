import { readChatEvents } from '../utils/chatEvents.js'
import { createChatEventBatcher } from '../utils/chatEventBatcher.js'
import { api, readToken } from './http'

/**
 * 流式对话（SSE）
 *
 * 为什么不用 axios：浏览器端 axios 拿不到增量 body，必须用 fetch + ReadableStream 手写解析。
 *
 * 后端事件契约（见 docs/API_CONTRACT.md）：
 *   {"session_id": 1} / {"content": "增量"} / {"tool_call": "web_search"}
 *   {"citations": [...]} / {"done": true} / {"error": "原因"}
 *
 * @param {object}   options
 * @param {string}   options.message    提问内容
 * @param {string}   options.mode       agent | kb | interview
 * @param {string}   [options.sessionId] 复用会话；不传则由后端新建
 * @param {number}   [options.userId]   后端会按令牌归位，传不传都安全
 * @param {AbortSignal} [options.signal] 取消（用户点「停止」时中断）
 * @param {(event: object) => void} options.onEvent 事件回调
 * @returns {Promise<void>} 流结束时 resolve；网络/解析错误时 reject
 */
export async function streamChat({ message, mode = 'agent', sessionId, userId, fastReply = true, attachmentIds = [], signal, onEvent }) {
  const token = readToken()
  const response = await fetch('/api/chat/stream', {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      Accept: 'text/event-stream',
      ...(token ? { 'X-User-Token': token } : {}),
    },
    body: JSON.stringify({ message, mode, sessionId: sessionId || null, userId: userId ?? null, fastReply, attachmentIds }),
    signal,
  })

  if (!response.ok) {
    // 401/403 由拦截器风格统一提示；这里把后端 message 抛出去
    let detail = ''
    try {
      detail = (await response.json())?.message || ''
    } catch {
      /* 非 JSON 响应 */
    }
    throw new Error(detail || `请求失败（HTTP ${response.status}）`)
  }
  if (!response.body) {
    throw new Error('当前浏览器不支持流式响应')
  }

  const events = createChatEventBatcher(onEvent)
  try {
    await readChatEvents(response.body.getReader(), events.push)
  } finally {
    // Includes user cancellation, network failure, and EOF without a done event.
    events.close()
  }
}

/** 运行中实时引导：向仍在生成的会话注入纠偏消息 */
export const steerChat = ({ sessionId, message }) => api.post('/chat/steer', { sessionId, message })

/** 未命中双出口：转智能问答 / 全库重搜 */
export const chatTransferApi = {
  transferToAgent: (payload) => api.post('/chat/transfer-to-agent', payload),
  retryFullLibrary: (payload) => api.post('/chat/retry-full-library', payload),
}

/** 把智能问答结果写回知识库 */
export const knowledgeWriteApi = {
  write: (payload) => api.post('/kb/write', payload),
}
