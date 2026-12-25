/** Read UTF-8 SSE without depending on a framework or HTTP client. */
export async function readChatEvents(reader, onEvent) {

  const decoder = new TextDecoder('utf-8')
  let buffer = ''

  try {
    for (;;) {
      const { value, done } = await reader.read()
      if (done) break
      buffer += decoder.decode(value, { stream: true })

      // SSE 以空行分隔事件；\r\n 也要兼容
      let sep = findSeparator(buffer)
      while (sep) {
        const raw = buffer.slice(0, sep.index)
        buffer = buffer.slice(sep.index + sep.length)
        dispatch(raw, onEvent)
        sep = findSeparator(buffer)
      }
    }
    buffer += decoder.decode()
    // 收尾：个别服务端不补最后的空行
    if (buffer.trim()) {
      dispatch(buffer, onEvent)
    }
  } finally {
    reader.cancel().catch(() => {})
  }
}

function findSeparator(text) {
  const lf = text.indexOf('\n\n')
  const crlf = text.indexOf('\r\n\r\n')
  if (lf === -1 && crlf === -1) return null
  if (crlf !== -1 && (lf === -1 || crlf < lf)) return { index: crlf, length: 4 }
  return { index: lf, length: 2 }
}

/** 解析一个 SSE 事件块（可能有多行 data:） */
function dispatch(rawBlock, onEvent) {
  const dataLines = rawBlock
    .split(/\r?\n/)
    .filter((line) => line.startsWith('data:'))
    .map((line) => line.slice(5).trimStart())

  if (!dataLines.length) return
  const payload = dataLines.join('\n')
  if (!payload || payload === '[DONE]') return

  let json
  try {
    json = JSON.parse(payload)
  } catch {
    // 后端理论上都发 JSON；解析不了就当纯文本增量，避免整段丢失
    onEvent({ type: 'delta', content: payload })
    return
  }

  if (!json || typeof json !== 'object' || Array.isArray(json)) { onEvent({ type: 'delta', content: payload }); return }
  if (json.session_id != null) {
    onEvent({ type: 'session', sessionId: json.session_id })
  }
  if(json.user_message && json.user_message.id != null && typeof json.user_message.content === 'string') {
    onEvent({type:'user-message',message:json.user_message})
  }
  if (json.message && typeof json.message.content === 'string' && json.message.id != null) {
    onEvent({ type: 'message', message: json.message })
  }
  if (typeof json.content === 'string') {
    onEvent({ type: 'delta', content: json.content })
  }
  if (typeof json.request_id === 'string' && json.request_id.trim()) {
    onEvent({ type: 'request', requestId: json.request_id.trim() })
  }
  if (json.tool_call) {
    onEvent({ type: 'tool', name: json.tool_call })
  }
  if (json.route) {
    onEvent({ type: 'route', route: json.route, reason: typeof json.reason === 'string' ? json.reason : '' })
  }
  if (typeof json.status === 'string') {
    onEvent({ type: 'status', status: json.status })
  }
  if (json.execution && typeof json.execution === 'object') {
    const raw = json.execution
    const execution = {}
    for (const key of ['status', 'stopReason', 'terminalReason']) {
      if (typeof raw[key] === 'string' && raw[key].trim()) execution[key] = raw[key].trim()
    }
    for (const key of ['modelCalls', 'maxModelCalls', 'toolCalls', 'maxToolCalls', 'usageCalls', 'reportedTotalTokens', 'retrievedChunks', 'retrievalMs']) {
      const value = raw[key]
      if (typeof value === 'number' && Number.isFinite(value) && value >= 0) execution[key] = value
    }
    if (typeof raw.truncated === 'boolean') execution.truncated = raw.truncated
    onEvent({ type: 'execution', execution })
  }
  if (json.metrics && typeof json.metrics === 'object') {
    const metrics = {}
    for (const key of ['routingMs', 'preparationMs', 'firstModelEventMs', 'firstContentMs', 'generationFirstContentMs', 'totalMs']) {
      const value = json.metrics[key]
      if (typeof value === 'number' && Number.isFinite(value) && value >= -1) metrics[key] = value
    }
    onEvent({ type: 'metrics', metrics })
  }
  if (Array.isArray(json.citations)) {
    onEvent({ type: 'citations', citations: json.citations })
  }
  if (json.miss) {
    // 服务端明确判定"检索未命中"（没有调模型，走双出口）。前端据此显示跳转按钮，不做二次推断。
    onEvent({ type: 'miss' })
  }
  if (json.steer_applied && typeof json.steer_applied === 'object') {
    onEvent({ type: 'steer-applied', payload: json.steer_applied })
  }
  if (json.done) {
    onEvent({ type: 'done' })
  }
  if (json.error) {
    onEvent({ type: 'error', message: json.error })
  }
}

