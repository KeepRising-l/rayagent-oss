/**
 * 知识库展示用的小工具
 *
 * 放这里而不是组件内部，是因为文档列表 / 分片抽屉 / 引用卡片都要用同一套状态文案与配色，
 * 分散实现迟早会漂移（旧版 index.html 里就是每处各写一份 map）。
 */

/** 状态 → 中文文案（对齐后端 DocumentStatus 枚举描述） */
const STATUS_LABEL = {
  PENDING: '排队中',
  PUBLISHED: '排队中',
  PROCESSING: '处理中',
  SUCCEEDED: '就绪',
  CANCELLED: '已取消',
  PARSING: '解析中',
  READY: '就绪',
  FAILED: '失败',
}

/** 状态 → 语气（配色只用 tokens 的 --ok / --warn / --danger） */
const STATUS_TONE = {
  PENDING: 'pending',
  PUBLISHED: 'pending',
  PROCESSING: 'warn',
  SUCCEEDED: 'ok',
  CANCELLED: 'pending',
  PARSING: 'warn',
  READY: 'ok',
  FAILED: 'danger',
}

export function statusLabel(status) {
  return STATUS_LABEL[status] || status || '未知'
}

export function statusTone(status) {
  return STATUS_TONE[status] || 'pending'
}

/** 后端给的是 LocalDateTime.toString()（2024-05-01T10:20:30），直接展示太生硬 */
export function formatTime(value) {
  if (!value) return '—'
  const text = String(value).replace('T', ' ')
  return text.length > 16 ? text.slice(0, 16) : text
}

export function formatSize(bytes) {
  const size = Number(bytes)
  if (!size) return ''
  if (size < 1024) return `${size} B`
  if (size < 1024 * 1024) return `${(size / 1024).toFixed(1)} KB`
  return `${(size / 1024 / 1024).toFixed(1)} MB`
}

/**
 * 在文本里标出命中片段
 *
 * 用「切段」而不是 innerHTML：分片内容来自用户上传的文档，
 * 拼 HTML 等于给自己开后门，切成 [{text,hit}] 交给模板插值天然转义。
 * 只标前 5 处，避免长分片里满屏都是高亮反而看不清。
 */
export function splitHighlight(text, keyword, limit = 5) {
  const source = text == null ? '' : String(text)
  const needle = (keyword || '').trim()
  if (!needle) return [{ text: source, hit: false }]

  const lowerSource = source.toLowerCase()
  const lowerNeedle = needle.toLowerCase()
  const parts = []
  let cursor = 0
  let count = 0

  while (count < limit) {
    const index = lowerSource.indexOf(lowerNeedle, cursor)
    if (index < 0) break
    if (index > cursor) parts.push({ text: source.slice(cursor, index), hit: false })
    parts.push({ text: source.slice(index, index + needle.length), hit: true })
    cursor = index + needle.length
    count += 1
  }

  if (!parts.length) return [{ text: source, hit: false }]
  if (cursor < source.length) parts.push({ text: source.slice(cursor), hit: false })
  return parts
}
