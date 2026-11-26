/**
 * 面试模块内的小工具
 *
 * 为什么不复用全局 Markdown 组件：面试正文只用到标题/列表/加粗这几种子集，
 * 自包含实现可避免与 ChatView 模块互相耦合（谁的渲染器改坏都不影响对方）。
 */

function escapeHtml(text) {
  return String(text ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;')
}

/**
 * 渲染正文用的 Markdown 子集
 * 支持：# 标题、- / 1. 列表、> 引用、``` 代码块、**粗体**、`行内代码`
 * 安全前提：先整体转义 HTML，再插入受控标签，因此模型输出里的 <script> 不会被执行。
 */
export function renderMarkdown(source) {
  const lines = escapeHtml(source || '').split('\n')
  const out = []
  let listType = ''
  let inFence = false
  let fence = []

  const closeList = () => {
    if (listType) {
      out.push(`</${listType}>`)
      listType = ''
    }
  }

  for (const line of lines) {
    if (/^```/.test(line.trim())) {
      if (inFence) {
        out.push(`<pre class="md-code"><code>${fence.join('\n')}</code></pre>`)
        fence = []
        inFence = false
      } else {
        closeList()
        inFence = true
      }
      continue
    }
    if (inFence) {
      fence.push(line)
      continue
    }

    const heading = line.match(/^(#{1,6})\s+(.*)$/)
    if (heading) {
      closeList()
      const level = Math.min(heading[1].length + 1, 6) // 正文里 h1 降级为 h2，避免压过页面标题
      out.push(`<h${level}>${inline(heading[2])}</h${level}>`)
      continue
    }

    const bullet = line.match(/^\s*[-*+]\s+(.*)$/)
    const ordered = line.match(/^\s*\d+[.)]\s+(.*)$/)
    if (bullet || ordered) {
      const want = bullet ? 'ul' : 'ol'
      if (listType !== want) {
        closeList()
        out.push(`<${want}>`)
        listType = want
      }
      out.push(`<li>${inline((bullet || ordered)[1])}</li>`)
      continue
    }

    // 注意：整体转义在前，所以这里匹配的是已转义的 &gt; 而不是 >
    const quote = line.match(/^&gt;\s?(.*)$/)
    if (quote) {
      closeList()
      out.push(`<blockquote>${inline(quote[1])}</blockquote>`)
      continue
    }

    if (!line.trim()) {
      closeList()
      continue
    }

    closeList()
    out.push(`<p>${inline(line)}</p>`)
  }

  if (inFence && fence.length) {
    out.push(`<pre class="md-code"><code>${fence.join('\n')}</code></pre>`)
  }
  closeList()
  return out.join('')
}

/** 行内语法：先处理 ** 再处理 `，避免把加粗里的反引号吃掉 */
function inline(text) {
  return text
    .replace(/\*\*([^*]+)\*\*/g, '<strong>$1</strong>')
    .replace(/`([^`]+)`/g, '<code>$1</code>')
}

/** 纯文本也要保留换行（用户回答里的多行输入） */
export function renderPlain(text) {
  return escapeHtml(text).replace(/\n/g, '<br>')
}

/** 后端返回的是 LocalDateTime.toString()，直接 new Date() 在 Safari 会 NaN，故手动解析 */
export function formatTime(value) {
  if (!value) return '—'
  const match = String(value).match(/^(\d{4})-(\d{2})-(\d{2})[T ](\d{2}):(\d{2})/)
  if (!match) return String(value)
  const [, y, mo, d, h, mi] = match
  return `${y}-${mo}-${d} ${h}:${mi}`
}

/**
 * 把报告正文按 ## 标题切成分段
 * 后端没有评分字段（InterviewEntity 只有 report 文本），
 * 所以「评分维度」只能从正文标题解析 —— 这正是提示词里固定三个 ## 的原因。
 */
export function splitReportSections(report) {
  const text = (report || '').trim()
  if (!text) return []
  const matches = [...text.matchAll(/^#{1,6}\s+(.+)$/gm)]
  if (!matches.length) {
    return [{ title: '报告正文', body: text, words: countWords(text) }]
  }
  const sections = []
  const lead = text.slice(0, matches[0].index).trim()
  if (lead) {
    sections.push({ title: '概览', body: lead, words: countWords(lead) })
  }
  matches.forEach((match, index) => {
    const start = match.index + match[0].length
    const end = index + 1 < matches.length ? matches[index + 1].index : text.length
    const body = text.slice(start, end).trim()
    sections.push({ title: match[1].trim(), body, words: countWords(body) })
  })
  return sections
}

/** 中英混排的粗略字数：中文按字符、英文按词，够用即可，仅用于展示篇幅 */
function countWords(text) {
  const cjk = (text.match(/[\u4e00-\u9fa5]/g) || []).length
  const words = (text.replace(/[\u4e00-\u9fa5]/g, ' ').match(/[A-Za-z0-9]+/g) || []).length
  return cjk + words
}

/** 文档状态徽标色（知识库文档有 READY/PENDING/FAILED 等状态） */
export function docTone(status) {
  if (status === 'READY') return 'ok'
  if (status === 'FAILED') return 'bad'
  return 'muted'
}
