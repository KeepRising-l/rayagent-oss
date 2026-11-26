/** RayContent v1: data only. Unknown/invalid blocks remain readable Markdown. */
export const CONTENT_VERSION = 1
const TYPES = new Set(['markdown', 'diagram', 'image', 'image_gallery', 'link_card', 'progress', 'quiz', 'timeline', 'slider_demo', 'html_preview'])
const text = (s, max = 500) => typeof s === 'string' && s.length > 0 && s.length <= max
const number = (n, min, max) => Number.isFinite(n) && n >= min && n <= max
const array = (a, min, max, check) => Array.isArray(a) && a.length >= min && a.length <= max && a.every(check)
const id = s => text(s, 64) && /^[a-zA-Z0-9_-]+$/.test(s)
export function safeContentUrl(value) {
  if (!text(value, 2048) || /[\s\u0000-\u001f\u007f]/.test(value)) return ''
  try { const u = new URL(value); return ['http:', 'https:'].includes(u.protocol) && !u.username && !u.password ? u.href : '' } catch { return '' }
}
const image = b => !!b && !!safeContentUrl(b.url) && text(b.alt, 500)
export function validBlock(b) {
  if (!b || !id(b.id) || !TYPES.has(b.type)) return false
  switch (b.type) {
    case 'markdown': return text(b.text, 60000)
    case 'html_preview': return text(b.html, 60000) && (b.title == null || text(b.title))
    case 'image': return image(b)
    case 'image_gallery': return array(b.images, 1, 12, image)
    case 'link_card': return !!safeContentUrl(b.url) && text(b.title) && (b.description == null || text(b.description, 2000)) && (b.thumbnail == null || !!safeContentUrl(b.thumbnail)) && (b.source == null || b.source === 'web_search')
    case 'progress': return text(b.label) && number(b.value, 0, 100) && ['estimate', 'measured'].includes(b.basis) && (b.description == null || text(b.description, 2000))
    case 'quiz': return text(b.question, 2000) && array(b.options, 2, 8, o => o && id(o.id) && text(o.label, 1000)) && new Set(b.options.map(o => o.id)).size === b.options.length && (b.selectedOptionId == null || b.options.some(o => o.id === b.selectedOptionId)) && (b.submitted == null || typeof b.submitted === 'boolean') && (!b.submitted || !!b.selectedOptionId)
    case 'timeline': return text(b.title) && ['estimate', 'measured'].includes(b.basis) && array(b.phases, 1, 12, p => p && text(p.label) && number(p.durationMs, 0, 3600000)) && b.phases.some(p => p.durationMs > 0)
    case 'slider_demo': return text(b.label) && ['multiply', 'add'].includes(b.operation) && number(b.min, -100, 100) && number(b.max, -100, 100) && b.max > b.min && number(b.step, 0.01, b.max - b.min) && number(b.value, b.min, b.max) && array(b.values, 1, 24, n => number(n, -1000, 1000))
    case 'diagram': return text(b.title) && array(b.nodes, 1, 24, n => n && id(n.id) && text(n.label, 120)) && new Set(b.nodes.map(n => n.id)).size === b.nodes.length && array(b.edges, 0, 48, e => e && b.nodes.some(n => n.id === e.from) && b.nodes.some(n => n.id === e.to) && (e.label == null || text(e.label, 120)))
    default: return false
  }
}
export function validateEnvelope(value) {
  if (!value || value.version !== 1 || !Array.isArray(value.blocks) || !value.blocks.length || value.blocks.length > 40) return null
  if (JSON.stringify(value).length > 240000) return null
  const seen = new Set()
  return { version: 1, blocks: value.blocks.map((b, i) => {
    if (validBlock(b) && !seen.has(b.id)) { seen.add(b.id); return b }
    return { id: `invalid-${i}`, type: 'markdown', text: `内容块格式不支持，保留原始数据：\n\n\`\`\`json\n${JSON.stringify(b, null, 2)}\n\`\`\`` }
  }) }
}
/** Only the explicit ray-content fence is interpreted, never arbitrary JSON/code. */
export function parseMessageContent(content, { streaming = false } = {}) {
  const source = String(content || '')
  if (source.length > 300000) return null
  const pattern = /^```ray-content[ \t]*\r?\n([\s\S]*?)^```[ \t]*(?:\r?\n|$)/gm
  let match, start = 0, blocks = [], found = false, segment = 0, part = 0
  while ((match = pattern.exec(source))) {
    if (match.index > start) blocks.push({ id: `text-${segment++}`, type: 'markdown', text: source.slice(start, match.index) })
    try {
      const envelope = validateEnvelope(JSON.parse(match[1]))
      if (!envelope) throw new Error('unsupported version')
      // Namespace envelope block IDs so mixed fences never share interaction identity.
      blocks.push(...envelope.blocks.map(b => ({ ...b, id: `part${part}-${b.id}` })))
      found = true
    } catch { blocks.push({ id: `text-${segment++}`, type: 'markdown', text: match[0] }) }
    start = pattern.lastIndex
    part++
  }
  const tail = source.slice(start)
  const pendingAt = streaming ? tail.search(/^```ray-content[ \t]*(?:\r?\n|$)/m) : -1
  if (pendingAt >= 0) {
    if (pendingAt) blocks.push({ id: `text-${segment++}`, type: 'markdown', text: tail.slice(0, pendingAt) })
    blocks.push({ id: 'pending-content', type: 'markdown', text: '正在生成内容组件…' })
    found = true
  } else if (start < source.length) blocks.push({ id: `text-${segment}`, type: 'markdown', text: tail })
  if (!found) return null
  if (blocks.length > 80) return null
  return { version: 1, blocks, pending: streaming }
}
export function blockText(b) {
  switch (b.type) {
    case 'markdown': return b.text
    case 'html_preview': return `${b.title || 'HTML'}\n\`\`\`html\n${b.html}\n\`\`\``
    case 'image': return `![${b.alt}](${b.url})`
    case 'image_gallery': return b.images.map(i => `![${i.alt}](${i.url})`).join('\n')
    case 'link_card': return `[${b.title}](${b.url})${isSearchSource(b) ? '' : `\n${b.description || ''}`}`
    case 'quiz': return `${b.question}\n${b.options.map(o => `${o.id === b.selectedOptionId ? '☑' : '○'} ${o.label}`).join('\n')}`
    case 'progress': return `${b.label}：${b.value}%（${b.basis === 'estimate' ? '估计' : '测量'}）${b.description || ''}`
    case 'timeline': return `${b.title}（${b.basis === 'estimate' ? '估计' : '测量'}）\n${b.phases.map(p => `${p.label}：${p.durationMs}ms`).join('\n')}\n顺序总计：${timelineTotals(b.phases).sequential}ms；并行总计：${timelineTotals(b.phases).parallel}ms`
    case 'slider_demo': return `${b.label}（初始参数 ${b.value}，${b.operation}）：${sliderValues(b, b.value).join(', ')}`
    case 'diagram': return `${b.title}\n${b.edges.length ? b.edges.map(e => `${b.nodes.find(n => n.id === e.from).label} → ${b.nodes.find(n => n.id === e.to).label}${e.label ? `（${e.label}）` : ''}`).join('\n') : b.nodes.map(n => n.label).join('\n')}`
    default: return ''
  }
}

export function isSearchSource(block) {
  // 兼容旧版服务器生成的 source-N 卡片；解析器会添加 partN- 命名空间。
  return block.type === 'link_card' && (block.source === 'web_search' || /^(?:part\d+-)?source-\d+$/.test(block.id))
}

export function splitSearchSources(blocks) {
  const body = [], sources = [], seen = new Set()
  for (const block of blocks) {
    if (!isSearchSource(block)) { body.push(block); continue }
    const url = safeContentUrl(block.url)
    if (!url || seen.has(url)) continue
    seen.add(url)
    sources.push({ id: block.id, title: block.title, url, hostname: new URL(url).hostname })
  }
  return { body, sources }
}
export function readableContent(content) {
  const parsed = parseMessageContent(content)
  return parsed ? parsed.blocks.map(blockText).join('\n\n') : content
}
export function sliderValues(block, value) {
  return block.values.map(n => Math.round((block.operation === 'multiply' ? n * value : n + value) * 100) / 100)
}
export function timelineTotals(phases) {
  return { sequential: phases.reduce((n, p) => n + p.durationMs, 0), parallel: Math.max(...phases.map(p => p.durationMs)) }
}

/** Bounded layered layout; cycles remain drawable and cannot stall topological traversal. */
export function diagramLayout(block) {
  const incoming = new Map(block.nodes.map(n => [n.id, 0]))
  const rank = new Map(block.nodes.map(n => [n.id, 0]))
  for (const e of block.edges) incoming.set(e.to, incoming.get(e.to) + 1)
  const queue = block.nodes.filter(n => incoming.get(n.id) === 0).map(n => n.id)
  const visited = new Set()
  for (let i = 0; i < queue.length; i++) {
    const id = queue[i]; visited.add(id)
    for (const e of block.edges.filter(e => e.from === id)) {
      rank.set(e.to, Math.max(rank.get(e.to), rank.get(id) + 1))
      incoming.set(e.to, incoming.get(e.to) - 1)
      if (incoming.get(e.to) === 0) queue.push(e.to)
    }
  }
  let nextRank = Math.max(...rank.values()) + 1
  for (const n of block.nodes) if (!visited.has(n.id)) rank.set(n.id, nextRank++)
  const groups = []
  for (const n of block.nodes) (groups[rank.get(n.id)] ||= []).push(n)
  const width = Math.max(560, ...groups.filter(Boolean).map(g => g.length * 260 + 40))
  const nodes = block.nodes.map(n => {
    const group = groups[rank.get(n.id)]
    return { ...n, x: width / 2 + (group.indexOf(n) - (group.length - 1) / 2) * 260, y: rank.get(n.id) * 120 + 50 }
  })
  return { nodes, width, height: groups.length * 120, positions: Object.fromEntries(nodes.map(n => [n.id, n])) }
}
