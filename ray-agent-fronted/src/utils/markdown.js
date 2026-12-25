// 只注册用得到的语言：整包 highlight.js 会把对话页 chunk 顶到 ~1MB，
// 按需注册后降到 1/5 左右，答辩演示首屏也更快
import hljs from 'highlight.js/lib/core'
import bash from 'highlight.js/lib/languages/bash'
import c from 'highlight.js/lib/languages/c'
import cpp from 'highlight.js/lib/languages/cpp'
import csharp from 'highlight.js/lib/languages/csharp'
import css from 'highlight.js/lib/languages/css'
import go from 'highlight.js/lib/languages/go'
import java from 'highlight.js/lib/languages/java'
import javascript from 'highlight.js/lib/languages/javascript'
import json from 'highlight.js/lib/languages/json'
import kotlin from 'highlight.js/lib/languages/kotlin'
import markdown from 'highlight.js/lib/languages/markdown'
import plaintext from 'highlight.js/lib/languages/plaintext'
import python from 'highlight.js/lib/languages/python'
import rust from 'highlight.js/lib/languages/rust'
import sql from 'highlight.js/lib/languages/sql'
import typescript from 'highlight.js/lib/languages/typescript'
import xml from 'highlight.js/lib/languages/xml'
import yaml from 'highlight.js/lib/languages/yaml'
import { Marked, Renderer } from 'marked'
import { buildPreviewDocument } from './htmlPreview.js'
import { readableContent } from './contentBlocks.js'
import { renderLatexMath, renderMermaidSvg } from './mathAndMermaid.js'
import { createTextCache } from './textCache.js'

// 别名（js / sh / html / yml 等）由各语言定义自带，无需手工补
const LANGUAGES = {
  bash, c, cpp, csharp, css, go, java, javascript, json,
  kotlin, markdown, plaintext, python, rust, sql, typescript, xml, yaml,
}

Object.entries(LANGUAGES).forEach(([name, definition]) => {
  hljs.registerLanguage(name, definition)
})

/**
 * Markdown 渲染（对话气泡专用）
 *
 * 为什么单独建一个模块而不是散在组件里：
 *   1. 安全策略必须只有一份 —— LLM 的输出属于「不可信内容」，只要有一处用默认 marked，
 *      就可能把 <script>/<img onerror> 原样注入 DOM；
 *   2. 代码块要带语言标签 + 复制按钮，这是模板字符串层面的改动，用 renderer 覆盖比事后正则替换稳；
 *   3. 流式渲染每几十毫秒就要解析一次，解析器实例必须复用，不能每次 new Marked()。
 */

/** 兜底转义：hljs 也可能被畸形代码片段弄抛错，出错时退化成纯文本 */
export function escapeHtml(text) {
  return String(text)
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;')
}

/**
 * 高亮结果缓存：流式重渲染整篇 markdown 时，已完成的代码块内容不再变化，
 * 命中缓存可跳过最贵的 highlightAuto（未标注语言时遍历全部注册语言）。
 * 键为「语言 \0 代码」，条目数超限整体清空（代码块数量级很小，无需 LRU）。
 */
const HIGHLIGHT_CACHE = new Map()
const HIGHLIGHT_CACHE_MAX = 1000

/** 优先按标记语言高亮，未标注或不认识时交给自动识别 */
function highlight(code, lang) {
  const language = String(lang || '').trim().toLowerCase()
  const key = language + '\u0000' + code
  const cached = HIGHLIGHT_CACHE.get(key)
  if (cached) return cached
  let result
  try {
    if (language && hljs.getLanguage(language)) {
      result = { value: hljs.highlight(code, { language, ignoreIllegals: true }).value, language }
    } else {
      const auto = hljs.highlightAuto(code)
      result = { value: auto.value, language: auto.language || 'text' }
    }
  } catch {
    result = { value: escapeHtml(code), language: language || 'text' }
  }
  if (HIGHLIGHT_CACHE.size >= HIGHLIGHT_CACHE_MAX) HIGHLIGHT_CACHE.clear()
  HIGHLIGHT_CACHE.set(key, result)
  return result
}

/**
 * 代码块渲染
 *
 * 复制按钮只渲染出 DOM，点击交给容器上的一次性事件委托处理
 * （流式重渲染会替换 innerHTML，逐块绑 listener 会不断泄漏）。
 */
function renderCode({ text, lang }, deferHtml = false) {
  const requestedLanguage = String(lang || '').trim().split(/\s+/)[0].toLowerCase()
  const { value, language } = highlight(text, requestedLanguage)
  const label = escapeHtml(language || 'text')
  if (['html', 'htm', 'svg'].includes(requestedLanguage)) {
    const isSvg = requestedLanguage === 'svg'
    const previewSource = isSvg
      ? `<style>html,body{margin:0;padding:16px;min-height:100%;display:grid;place-items:center;background:#fff;box-sizing:border-box}svg{max-width:100%;height:auto;display:block}</style>${text}`
      : text
    const titleLabel = isSvg ? 'SVG' : 'HTML'
    const stage = deferHtml
      ? `<p class="artifact-pending" role="status">正在生成${isSvg ? '图像' : '网页'}，完成后自动展示…</p>`
      : `<iframe title="内嵌 ${titleLabel} 预览" sandbox="allow-scripts" referrerpolicy="no-referrer" loading="lazy" srcdoc="${escapeHtml(buildPreviewDocument(previewSource))}"></iframe>`
    return '<div class="code-block html-artifact">' +
      `<div class="code-head"><span class="artifact-label"><span aria-hidden="true">&lt;/&gt;</span> ${titleLabel}</span>` +
      `<span class="code-actions"><button type="button" class="artifact-reload" aria-label="重新运行 ${titleLabel}" title="重新运行">↻</button>` +
      '<button type="button" class="code-copy" aria-label="复制代码">复制</button>' +
      `<button type="button" class="artifact-toggle" aria-label="查看 ${titleLabel} 代码" aria-pressed="false" title="代码">&lt;/&gt;</button></span></div>` +
      `<div class="artifact-stage">${stage}</div>` +
      `<pre class="code-body artifact-source" hidden><code class="hljs language-${label}">${value}</code></pre></div>`
  }
  if (requestedLanguage === 'mermaid') {
    const svg = deferHtml ? '' : renderMermaidSvg(text)
    if (deferHtml || svg) {
      const stage = deferHtml
        ? '<p class="artifact-pending" role="status">正在生成图表，完成后自动展示…</p>'
        : svg
      return '<div class="code-block mermaid-artifact">' +
        '<div class="code-head"><span class="artifact-label"><span aria-hidden="true">◇</span> Mermaid 图表</span>' +
        '<span class="code-actions"><button type="button" class="code-copy" aria-label="复制代码">复制</button>' +
        '<button type="button" class="artifact-toggle" aria-label="查看 Mermaid 代码" aria-pressed="false" title="代码">&lt;/&gt;</button></span></div>' +
        `<div class="artifact-stage mermaid-stage">${stage}</div>` +
        `<pre class="code-body artifact-source" hidden><code class="hljs language-${label}">${value}</code></pre></div>`
    }
  }
  return (
    '<div class="code-block">' +
    `<div class="code-head"><span class="code-lang">${label}</span>` +
    '<span class="code-actions"><button type="button" class="code-copy" aria-label="复制代码">复制</button></span></div>' +
    `<pre class="code-body"><code class="hljs language-${label}">${value}</code></pre>` +
    '</div>'
  )
}

/** 取一组行内 token 的原始文本（仅纯文本场景用） */
const rawTextOf = (tokens) => (tokens || []).map((token) => token.raw || token.text || '').join('')

/**
 * 纯文本渲染器
 *
 * 全部走 parser.textRenderer（marked 内置的「只取文字」渲染器），
 * 这样 **加粗**、[链接](url)、`code`、表格都不会污染关键词判定结果。
 */
const plainRenderer = {
  html: () => '',
  heading: (token) => `${rawTextOf(token.tokens)}\n`,
  paragraph(token) {
    return `${this.parser.parseInline(token.tokens, this.parser.textRenderer)}\n`
  },
  blockquote(token) {
    return `${this.parser.parse(token.tokens)}\n`
  },
  list(token) {
    return token.items.map((item) => this.parser.parse(item.tokens)).join('\n')
  },
  listitem(token) {
    return `${this.parser.parse(token.tokens)}\n`
  },
  table(token) {
    return token.rows.map((row) => row.map((cell) => rawTextOf(cell.tokens)).join(' | ')).join('\n')
  },
  tablecell: (token) => rawTextOf(token.tokens),
  code: (token) => `${token.text}\n`,
  hr: () => '\n',
  space: () => '\n',
  strong(token) {
    return this.parser.parseInline(token.tokens, this.parser.textRenderer)
  },
  em(token) {
    return this.parser.parseInline(token.tokens, this.parser.textRenderer)
  },
  del(token) {
    return this.parser.parseInline(token.tokens, this.parser.textRenderer)
  },
  codespan: (token) => token.text,
  br: () => '\n',
  link(token) {
    return this.parser.parseInline(token.tokens, this.parser.textRenderer)
  },
  image: (token) => token.text || '',
  text(token) {
    return token.tokens ? this.parser.parseInline(token.tokens, this.parser.textRenderer) : token.text
  },
  checkbox: (token) => (token.checked ? '[x] ' : '[ ] '),
}

/**
 * 安全渲染器
 *
 * html(): 返回空串 = 直接丢弃原始 HTML 块与内联标签，
 *         这样 <script>、<iframe>、onerror 之类的注入面在解析阶段就被消掉，
 *         不依赖任何第三方净化库（任务要求不新增依赖）。
 */
/** 仅接受网页地址和相对地址；阻断 javascript、data 等可执行协议。 */
export function safeMarkdownUrl(value) {
  const raw = String(value || '').trim()
  if (!raw || /[\u0000-\u0020\u007f]/.test(raw)) return ''
  try {
    const url = new URL(raw, 'https://markdown.invalid/')
    return ['http:', 'https:'].includes(url.protocol) ? raw : ''
  } catch {
    return ''
  }
}

const mathExtensions = [
  {
    name: 'blockMath',
    level: 'block',
    start(src) {
      const idx = src.search(/(?:\$\$|\\\[)/)
      return idx >= 0 ? idx : undefined
    },
    tokenizer(src) {
      const match = src.match(/^(?:\$\$([\s\S]+?)\$\$|\\\[([\s\S]+?)\\\])[ \t]*(?:\r?\n|$)/)
      if (!match) return undefined
      return {
        type: 'blockMath',
        raw: match[0],
        text: (match[1] ?? match[2] ?? '').trim(),
      }
    },
    renderer(token) {
      return renderLatexMath(token.text, true)
    },
  },
  {
    name: 'inlineMath',
    level: 'inline',
    start(src) {
      const idx = src.search(/(?:\$|\\\(|\\\[)/)
      return idx >= 0 ? idx : undefined
    },
    tokenizer(src) {
      const blockInline = src.match(/^(?:\$\$([\s\S]+?)\$\$|\\\[([\s\S]+?)\\\])/)
      if (blockInline) {
        return {
          type: 'inlineMath',
          raw: blockInline[0],
          text: (blockInline[1] ?? blockInline[2] ?? '').trim(),
          displayMode: true,
        }
      }
      const parenMatch = src.match(/^\\\(([\s\S]+?)\\\)/)
      if (parenMatch) {
        return {
          type: 'inlineMath',
          raw: parenMatch[0],
          text: parenMatch[1].trim(),
          displayMode: false,
        }
      }
      const dollarMatch = src.match(/^\$(?!\s)([^$\r\n]+?)(?<!\s)\$(?![0-9])/)
      if (dollarMatch) {
        return {
          type: 'inlineMath',
          raw: dollarMatch[0],
          text: dollarMatch[1].trim(),
          displayMode: false,
        }
      }
      return undefined
    },
    renderer(token) {
      return renderLatexMath(token.text, Boolean(token.displayMode))
    },
  },
]

function createMarkdown(deferHtml) {
  const instance = new Marked({ gfm: true, breaks: true, async: false })
  instance.use({
    extensions: mathExtensions,
    renderer: {
      html: () => '',
      code: token => renderCode(token, deferHtml),
      table(token) {
        return `<div class="table-scroll" role="region" aria-label="表格，可横向滚动" tabindex="0">${Renderer.prototype.table.call(this, token)}</div>`
      },
      link({ href, title, tokens }) {
        const label = this.parser.parseInline(tokens)
        const url = safeMarkdownUrl(href)
        if (!url) return label
        return `<a href="${escapeHtml(url)}" target="_blank" rel="noopener noreferrer"${title ? ` title="${escapeHtml(title)}"` : ''}>${label}</a>`
      },
      image({ href, text }) {
        const url = safeMarkdownUrl(href)
        const alt = escapeHtml(text || '图片')
        if (!url) return `<span class="image-unavailable">图片地址不可用：${alt}</span>`
        return `<span class="media-card"><button type="button" class="image-open" aria-label="放大查看图片：${alt}"><img class="md-image" src="${escapeHtml(url)}" alt="${alt}" loading="lazy" decoding="async" referrerpolicy="no-referrer"></button><span class="image-caption">${alt} · 点击放大</span></span>`
      },
    },
  })
  return instance
}

const md = createMarkdown(false)
const streamingMd = createMarkdown(true)

const plain = new Marked({ gfm: true, breaks: true, async: false })
plain.use({
  extensions: mathExtensions.map((ext) => ({
    ...ext,
    renderer: (token) => (ext.level === 'block' ? `${token.text}\n` : token.text),
  })),
  renderer: plainRenderer,
})

const RENDER_CACHE = createTextCache()
const PLAIN_CACHE = createTextCache()

/** Markdown → 安全 HTML（代码块含语言标签与复制按钮） */
export function renderMarkdown(source, { streaming = false } = {}) {
  if (!source) return ''
  const text = String(source)
  // Streaming snapshots are rarely reused and can retain hundreds of growing answers.
  const key = streaming ? null : text
  const cached = streaming ? undefined : RENDER_CACHE.get(key)
  if (cached !== undefined) return cached
  let html
  try {
    html = (streaming ? streamingMd : md).parse(text)
  } catch {
    // 解析失败不能白屏，退化成纯文本气泡
    html = `<p>${escapeHtml(text)}</p>`
  }
  if (!streaming) RENDER_CACHE.set(key, html)
  return html
}

/** Markdown → 纯文本（用于「未命中」等关键词判定） */
export function markdownToPlainText(source) {
  if (!source) return ''
  const key = String(source)
  const cached = PLAIN_CACHE.get(key)
  if (cached !== undefined) return cached
  let text
  try {
    text = plain.parse(readableContent(key))
  } catch {
    text = key
  }
  PLAIN_CACHE.set(key, text)
  return text
}
