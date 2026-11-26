import { readableContent } from '@/utils/contentBlocks'

const MODE_LABELS = {
  agent: '智能问答',
  kb: '知识库问答',
  doc: '文档精读',
  interview: '模拟面试',
}

function formatRole(role) {
  if (role === 'user') return '用户'
  if (role === 'assistant') return '助手'
  return '系统提示'
}

function sanitizeFileName(name) {
  const cleaned = String(name || '')
    .trim()
    .slice(0, 48)
    .replace(/[\\/:*?"<>|\r\n]+/g, '_')
    .replace(/\s+/g, ' ')
    .trim()
  return cleaned || 'RayAgent对话记录'
}

/**
 * 将当前对话消息列表整理为结构化 Markdown 文本（纯函数，便于测试与多端复用）。
 */
export function buildSessionMarkdown({ title = '', mode = 'agent', messages = [], exportedAt = new Date() } = {}) {
  const list = Array.isArray(messages) ? messages : []
  const resolvedTitle = String(title || '').trim() || 'RayAgent 对话记录'
  const modeLabel = MODE_LABELS[mode] || mode || '对话'
  const isoTime = exportedAt instanceof Date && !Number.isNaN(exportedAt.getTime())
    ? exportedAt.toISOString().replace('T', ' ').slice(0, 19)
    : String(exportedAt || '')

  const lines = [
    `# ${resolvedTitle}`,
    '',
    `- 模式：${modeLabel}`,
    `- 消息数：${list.length}`,
    ...(isoTime ? [`- 导出时间：${isoTime}`] : []),
    '',
  ]

  for (const msg of list) {
    if (!msg) continue
    const rawContent = readableContent(msg.content || '').trim()
    const attachments = Array.isArray(msg.attachments) ? msg.attachments : []
    const citations = Array.isArray(msg.citations) ? msg.citations : []
    const errorText = String(msg.error || '').trim()
    if (!rawContent && !attachments.length && !citations.length && !errorText) continue

    lines.push('---', '', `## ${formatRole(msg.role)}`, '')

    if (attachments.length) {
      const names = attachments.map((item) => item?.name || item?.title || item?.id).filter(Boolean)
      if (names.length) {
        lines.push(`- 附件：${names.join('、')}`, '')
      }
    }

    if (rawContent) {
      lines.push(rawContent, '')
    }

    if (citations.length) {
      lines.push('### 参考来源', '')
      citations.forEach((c, idx) => {
        const docTitle = c?.title || c?.documentTitle || (c?.documentId ? `文档 #${c.documentId}` : `片段 ${idx + 1}`)
        const score = Number.isFinite(Number(c?.similarity))
          ? `（相似度 ${(Number(c.similarity) * 100).toFixed(1)}%）`
          : ''
        const snippet = String(c?.content || '').replace(/\s+/g, ' ').trim().slice(0, 180)
        lines.push(`- **${docTitle}**${score}${snippet ? `：${snippet}` : ''}`)
      })
      lines.push('')
    }

    if (errorText) {
      lines.push(`> [错误] ${errorText}`, '')
    }
  }

  return `${lines.join('\n').trimEnd()}\n`
}

export function buildSessionExportFilename({ title = '', mode = 'agent' } = {}) {
  const base = sanitizeFileName(title || MODE_LABELS[mode] || 'RayAgent对话记录')
  return `${base}.md`
}

export function downloadMarkdownFile(filename, markdownText) {
  if (typeof document === 'undefined' || !markdownText) return false
  const blob = new Blob([markdownText], { type: 'text/markdown;charset=utf-8' })
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  link.download = filename || 'RayAgent对话记录.md'
  document.body.appendChild(link)
  link.click()
  link.remove()
  URL.revokeObjectURL(url)
  return true
}
