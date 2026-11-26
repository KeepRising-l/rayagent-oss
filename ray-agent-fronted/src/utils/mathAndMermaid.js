import { diagramLayout } from './contentBlocks.js'

function escapeHtml(text) {
  return String(text)
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;')
}

const LATEX_SYMBOLS = {
  '\\alpha': 'α', '\\beta': 'β', '\\gamma': 'γ', '\\delta': 'δ', '\\epsilon': 'ϵ', '\\varepsilon': 'ε',
  '\\zeta': 'ζ', '\\eta': 'η', '\\theta': 'θ', '\\iota': 'ι', '\\kappa': 'κ', '\\lambda': 'λ',
  '\\mu': 'μ', '\\nu': 'ν', '\\xi': 'ξ', '\\pi': 'π', '\\rho': 'ρ', '\\sigma': 'σ',
  '\\tau': 'τ', '\\upsilon': 'υ', '\\phi': 'ϕ', '\\varphi': 'φ', '\\chi': 'χ', '\\psi': 'ψ', '\\omega': 'ω',
  '\\Gamma': 'Γ', '\\Delta': 'Δ', '\\Theta': 'Θ', '\\Lambda': 'Λ', '\\Xi': 'Ξ', '\\Pi': 'Π',
  '\\Sigma': 'Σ', '\\Phi': 'Φ', '\\Psi': 'Ψ', '\\Omega': 'Ω',
  '\\infty': '∞', '\\partial': '∂', '\\nabla': '∇', '\\forall': '∀', '\\exists': '∃', '\\emptyset': '∅',
  '\\in': '∈', '\\notin': '∉', '\\subset': '⊂', '\\subseteq': '⊆', '\\supset': '⊃', '\\supseteq': '⊇',
  '\\cup': '∪', '\\cap': '∩', '\\pm': '±', '\\mp': '∓', '\\times': '×', '\\div': '÷', '\\cdot': '·',
  '\\leq': '≤', '\\le': '≤', '\\geq': '≥', '\\ge': '≥', '\\neq': '≠', '\\ne': '≠', '\\approx': '≈',
  '\\equiv': '≡', '\\propto': '∝', '\\sim': '∼', '\\to': '→', '\\rightarrow': '→', '\\leftarrow': '←',
  '\\Rightarrow': '⇒', '\\Leftarrow': '⇐', '\\leftrightarrow': '↔', '\\Leftrightarrow': '⇔',
  '\\mapsto': '↦', '\\sum': '∑', '\\prod': '∏', '\\int': '∫', '\\oint': '∮',
  '\\cdots': '⋯', '\\ldots': '…', '\\dots': '…', '\\angle': '∠', '\\perp': '⊥', '\\parallel': '∥',
}

const SYMBOL_REGEX = new RegExp(
  Object.keys(LATEX_SYMBOLS)
    .sort((a, b) => b.length - a.length)
    .map((k) => k.replace(/\\/g, '\\\\'))
    .join('|') + '(?![a-zA-Z])',
  'g',
)

function formatLatexInner(escaped) {
  let out = escaped
    .replace(/\\left\s*([()[\]|{}])/g, '$1')
    .replace(/\\right\s*([()[\]|{}])/g, '$1')
    .replace(/\\left\\\{/g, '{')
    .replace(/\\right\\\}/g, '}')
    .replace(/\\,/g, ' ')
    .replace(/\\;/g, ' ')
    .replace(/\\quad/g, '  ')
    .replace(/\\qquad/g, '    ')

  // Replace known symbols
  out = out.replace(SYMBOL_REGEX, (match) => LATEX_SYMBOLS[match] || match)

  // \text{...}, \mathrm{...}, \mathbf{...}
  for (let i = 0; i < 4; i += 1) {
    out = out.replace(/\\(?:text|mathrm)\{([^{}]*)\}/g, '<span class="math-rm">$1</span>')
    out = out.replace(/\\(?:mathbf|boldsymbol)\{([^{}]*)\}/g, '<strong>$1</strong>')
    out = out.replace(/\\sqrt\{([^{}]*)\}/g, '<span class="math-sqrt">√<span class="math-radicand">$1</span></span>')
    out = out.replace(
      /\\frac\{([^{}]*)\}\{([^{}]*)\}/g,
      '<span class="math-frac"><span class="math-num">$1</span><span class="math-den">$2</span></span>',
    )
  }

  // Superscripts and subscripts
  out = out
    .replace(/\^\{([^{}]+)\}/g, '<sup>$1</sup>')
    .replace(/\^([a-zA-Z0-9+-])/g, '<sup>$1</sup>')
    .replace(/_\{([^{}]+)\}/g, '<sub>$1</sub>')
    .replace(/_([a-zA-Z0-9+-])/g, '<sub>$1</sub>')

  // Clean up remaining benign LaTeX spacing/braces
  out = out.replace(/\\[a-zA-Z]+/g, (cmd) => cmd.slice(1))
  return out
}

/**
 * 将 LaTeX 数学公式安全渲染为结构化 HTML（零外部运行时依赖，严格转义防注入）
 */
export function renderLatexMath(tex, displayMode = false) {
  const raw = String(tex || '').trim()
  if (!raw) return ''
  const escaped = escapeHtml(raw)
  const formatted = formatLatexInner(escaped)
  if (displayMode) {
    return `<div class="math-block" role="math" aria-label="${escaped}"><span class="math-expr">${formatted}</span></div>`
  }
  return `<span class="math-inline" role="math" aria-label="${escaped}">${formatted}</span>`
}

function cleanNodeDef(token) {
  const raw = String(token || '').trim()
  if (!raw) return null
  // Match id[label], id(label), id{label}, id((label)), id([label]), or bare id
  const match = raw.match(/^([A-Za-z0-9_.\-\u4e00-\u9fa5]+)\s*(?:\(\((.+)\)\)|\(\[(.+)\]\)|\[\[(.+)\]\]|\[(.+)\]|\((.+)\)|\{(.+)\})?$/)
  if (!match) {
    const fallbackId = raw.replace(/\s+/g, '_').slice(0, 48)
    return { id: fallbackId, label: raw.replace(/^["']|["']$/g, '').slice(0, 80) }
  }
  const id = match[1]
  const rawLabel = match[2] ?? match[3] ?? match[4] ?? match[5] ?? match[6] ?? match[7] ?? id
  const label = String(rawLabel).replace(/^["']|["']$/g, '').trim() || id
  return { id, label: label.slice(0, 80) }
}

/**
 * 解析常见 Mermaid 语法（graph / flowchart / sequenceDiagram / stateDiagram）为节点与边
 */
export function parseMermaidGraph(source) {
  const lines = String(source || '')
    .split(/\r?\n/)
    .map((line) => line.trim())
    .filter((line) => line && !line.startsWith('%%'))

  if (!lines.length) return null

  const header = lines[0]
  const dirMatch = header.match(/^(?:graph|flowchart)\s+(TB|TD|BT|RL|LR)\b/i)
  const direction = dirMatch ? dirMatch[1].toUpperCase() : 'TD'
  const isSequence = /^sequenceDiagram\b/i.test(header)
  const isState = /^stateDiagram(?:-v2)?\b/i.test(header)
  const startIndex = dirMatch || isSequence || isState || /^(?:graph|flowchart)\b/i.test(header) ? 1 : 0

  const nodeMap = new Map()
  const edges = []

  const ensureNode = (def) => {
    if (!def || !def.id) return null
    const existing = nodeMap.get(def.id)
    if (!existing) {
      nodeMap.set(def.id, { id: def.id, label: def.label || def.id })
    } else if (def.label && def.label !== def.id && existing.label === existing.id) {
      existing.label = def.label
    }
    return nodeMap.get(def.id)
  }

  for (let i = startIndex; i < lines.length; i += 1) {
    const line = lines[i].replace(/;$/, '').trim()
    if (!line || /^(?:subgraph|end|direction|classDef|class|style|linkStyle|click)\b/i.test(line)) {
      continue
    }

    if (isSequence) {
      const partMatch = line.match(/^participant\s+([A-Za-z0-9_\u4e00-\u9fa5]+)(?:\s+as\s+(.+))?$/i)
      if (partMatch) {
        ensureNode({ id: partMatch[1], label: (partMatch[2] || partMatch[1]).replace(/^["']|["']$/g, '') })
        continue
      }
      const seqMatch = line.match(/^([A-Za-z0-9_\u4e00-\u9fa5]+)\s*[-=.]+>+[-+]*\s*([A-Za-z0-9_\u4e00-\u9fa5]+)\s*:\s*(.+)$/)
      if (seqMatch) {
        const from = ensureNode({ id: seqMatch[1], label: seqMatch[1] })
        const to = ensureNode({ id: seqMatch[2], label: seqMatch[2] })
        if (from && to) edges.push({ from: from.id, to: to.id, label: seqMatch[3].trim().slice(0, 80) })
        continue
      }
    }

    // Standard flowchart/state edge: A -->|label| B or A -- label --> B or A --> B
    const edgePipeMatch = line.match(/^(.+?)\s*(?:-->|==>|-\.->|---)\s*(?:\|([^|]+)\|\s*)?(.+)$/)
    const edgeInfixMatch = !edgePipeMatch && line.match(/^(.+?)\s*--\s*([^-|]+?)\s*(?:-->|---)\s*(.+)$/)

    if (edgeInfixMatch) {
      const from = ensureNode(cleanNodeDef(edgeInfixMatch[1]))
      const to = ensureNode(cleanNodeDef(edgeInfixMatch[3]))
      const label = edgeInfixMatch[2].trim()
      if (from && to) edges.push({ from: from.id, to: to.id, label })
      continue
    }

    if (edgePipeMatch) {
      const from = ensureNode(cleanNodeDef(edgePipeMatch[1]))
      const to = ensureNode(cleanNodeDef(edgePipeMatch[3]))
      const label = (edgePipeMatch[2] || '').trim()
      if (from && to) edges.push({ from: from.id, to: to.id, ...(label ? { label } : {}) })
      continue
    }

    // Standalone node definition
    const single = cleanNodeDef(line)
    if (single && single.label !== single.id) {
      ensureNode(single)
    }
  }

  const nodes = Array.from(nodeMap.values()).slice(0, 24)
  if (!nodes.length) return null
  const nodeIds = new Set(nodes.map((n) => n.id))
  const validEdges = edges.filter((e) => nodeIds.has(e.from) && nodeIds.has(e.to)).slice(0, 48)

  return { direction, nodes, edges: validEdges }
}

/**
 * 将 Mermaid 代码渲染为内联安全 SVG 图表（支持切换查看源码）
 */
export function renderMermaidSvg(source) {
  const parsed = parseMermaidGraph(source)
  if (!parsed) return ''

  const layout = diagramLayout({
    title: 'Mermaid',
    nodes: parsed.nodes,
    edges: parsed.edges,
  })

  const isHorizontal = parsed.direction === 'LR' || parsed.direction === 'RL'
  const width = isHorizontal ? Math.max(560, layout.height + 160) : layout.width
  const height = isHorizontal ? Math.max(220, layout.width * 0.65) : Math.max(160, layout.height + 20)

  const getCoord = (node) => {
    if (!isHorizontal) return { x: node.x, y: node.y }
    const normX = (node.y - 50) / Math.max(1, layout.height - 120)
    const normY = node.x / Math.max(1, layout.width)
    return {
      x: 110 + normX * Math.max(240, width - 220),
      y: Math.max(50, Math.min(height - 50, normY * height)),
    }
  }

  const coords = Object.fromEntries(layout.nodes.map((n) => [n.id, getCoord(n)]))

  const edgeSvg = parsed.edges
    .map((e) => {
      const from = coords[e.from]
      const to = coords[e.to]
      if (!from || !to) return ''
      const midX = (from.x + to.x) / 2
      const midY = (from.y + to.y) / 2
      const labelHtml = e.label
        ? `<rect x="${midX - 44}" y="${midY - 11}" width="88" height="20" rx="6" class="mermaid-edge-bg" />` +
          `<text x="${midX}" y="${midY + 3}" text-anchor="middle" class="mermaid-edge-label">${escapeHtml(e.label)}</text>`
        : ''
      return (
        `<line x1="${from.x}" y1="${from.y}" x2="${to.x}" y2="${to.y}" class="mermaid-edge" marker-end="url(#mermaid-arrow)" />` +
        labelHtml
      )
    })
    .join('')

  const nodeSvg = layout.nodes
    .map((n) => {
      const { x, y } = coords[n.id]
      const label = escapeHtml(n.label)
      const boxW = Math.min(220, Math.max(116, n.label.length * 14 + 32))
      return (
        `<g class="mermaid-node" transform="translate(${x},${y})">` +
        `<rect x="${-boxW / 2}" y="-22" width="${boxW}" height="44" rx="10" />` +
        `<text x="0" y="5" text-anchor="middle">${label}</text>` +
        `</g>`
      )
    })
    .join('')

  return (
    `<svg class="mermaid-svg" viewBox="0 0 ${Math.round(width)} ${Math.round(height)}" role="img" aria-label="Mermaid 图表">` +
    `<defs><marker id="mermaid-arrow" viewBox="0 0 10 10" refX="26" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse">` +
    `<path d="M 0 1 L 10 5 L 0 9 z" class="mermaid-arrow-path" /></marker></defs>` +
    edgeSvg +
    nodeSvg +
    `</svg>`
  )
}
