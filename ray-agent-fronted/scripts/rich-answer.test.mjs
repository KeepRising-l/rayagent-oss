import test from 'node:test'
import assert from 'node:assert/strict'
import { renderMarkdown, safeMarkdownUrl } from '../src/utils/markdown.js'
import { buildPreviewDocument } from '../src/utils/htmlPreview.js'

test('保留表格、列表、代码和图片，表格在独立容器内滚动', () => {
  const result = renderMarkdown('## 标题\n\n**重点**\n\n- 列表\n\n| 能力 | 状态 |\n| --- | --- |\n| 图片 | 支持 |\n\n![风景](/landscape.png)')
  for (const tag of ['<h2>', '<strong>', '<ul>', '<table>', 'class="table-scroll"', 'class="md-image"']) assert.ok(result.includes(tag), tag)
  assert.ok(result.includes('referrerpolicy="no-referrer"'))
})

test('原始 HTML 和危险链接不能在回答正文执行', () => {
  const result = renderMarkdown('<script>alert(1)</script>\n\n<img src=x onerror=alert(1)>\n\n[点击](javascript:alert%281%29)\n\n![图片](data:text/html,test)')
  assert.doesNotMatch(result, /<script|<img|href="javascript:/i)
  assert.ok(result.includes('图片地址不可用'))
  for (const address of ['javascript:alert(1)', 'data:image/svg+xml,test', 'vbscript:test', 'java\nscript:alert(1)']) assert.equal(safeMarkdownUrl(address), '')
  assert.equal(safeMarkdownUrl('https://example.com/a.png'), 'https://example.com/a.png')
  assert.equal(safeMarkdownUrl('/images/a.png'), '/images/a.png')
})

test('恶意图片属性不能跳出属性，正文保留 alt', () => {
  const result = renderMarkdown('![x" onerror="alert(1)](https://example.com/a.png)')
  assert.ok(result.includes('&quot;'))
  assert.doesNotMatch(result, /\sonerror="/)
})

test('HTML 默认输出内嵌沙箱，源码隐藏，普通代码块保持原样', () => {
  const html = renderMarkdown('```html\n<script>document.title="demo"</script>\n```')
  assert.ok(html.includes('html-artifact'))
  assert.ok(html.includes('sandbox="allow-scripts"'))
  assert.ok(html.includes('title="内嵌 HTML 预览"'))
  assert.ok(html.includes('artifact-source" hidden'))
  assert.ok(html.includes('aria-label="查看 HTML 代码"'))
  assert.doesNotMatch(html, /allow-same-origin|class="code-preview"/)
  assert.doesNotMatch(html, /<script>/)
  assert.doesNotMatch(renderMarkdown('```java\nclass Demo {}\n```'), /html-artifact|<iframe/)
})

test('流式生成时不执行半成品，结束后同一内容自动渲染', () => {
  const content = '```html\n<h1>完成</h1>\n```'
  const pending = renderMarkdown(content, { streaming: true })
  assert.ok(pending.includes('完成后自动展示'))
  assert.doesNotMatch(pending, /<iframe/)
  const complete = renderMarkdown(content)
  assert.ok(complete.includes('<iframe'))
  assert.doesNotMatch(complete, /artifact-pending/)
})

test('多段及嵌套的 HTML 块独立预览，srcdoc 无法跳出属性注入宿主页面', () => {
  const content = '```html\n<iframe srcdoc="x"></iframe><script>alert(1)</script>\n```\n\n> ```html\n> <h1>第二个</h1>\n> ```'
  const html = renderMarkdown(content)
  assert.equal((html.match(/title="内嵌 HTML 预览"/g) || []).length, 2)
  assert.doesNotMatch(html, /<script>|<iframe srcdoc="x"/)
  assert.ok(html.includes('&lt;iframe srcdoc=&quot;x&quot;'))
})

test('沙箱文档在模型 HTML 前设置 CSP，禁止外部接口与嵌套框架', () => {
  const source = '<script>window.demo = true</script>'
  const result = buildPreviewDocument(source)
  assert.ok(result.indexOf('Content-Security-Policy') < result.indexOf(source))
  assert.ok(result.includes("connect-src 'none'"))
  assert.ok(result.includes("frame-src 'none'"))
  assert.ok(result.includes("base-uri 'none'"))
  assert.ok(result.includes("form-action 'none'"))
})

test('支持 LaTeX 行内/块级数学公式与 Mermaid 图表安全渲染，阻断脚本注入', () => {
  const mathHtml = renderMarkdown('行内公式 $E = mc^2$ 与 $\\frac{a}{b} <script>alert(1)</script>$，以及块级公式：\n\n$$\n\\sum_{i=1}^{n} x_i \\leq \\infty\n$$')
  assert.ok(mathHtml.includes('class="math-inline"'))
  assert.ok(mathHtml.includes('class="math-block"'))
  assert.ok(mathHtml.includes('class="math-frac"'))
  assert.doesNotMatch(mathHtml, /<script>/)

  const mermaidSrc = '```mermaid\nflowchart TD\n  A["检索提问 <script>"] -->|召回| B[生成回答]\n```'
  const pendingMermaid = renderMarkdown(mermaidSrc, { streaming: true })
  assert.ok(pendingMermaid.includes('正在生成图表'))
  const doneMermaid = renderMarkdown(mermaidSrc)
  assert.ok(doneMermaid.includes('mermaid-artifact'))
  assert.ok(doneMermaid.includes('<svg class="mermaid-svg"'))
  assert.ok(doneMermaid.includes('生成回答'))
  assert.doesNotMatch(doneMermaid, /<script>/)
})
