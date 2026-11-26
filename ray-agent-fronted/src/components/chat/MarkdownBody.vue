<script setup>
import { nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'

import { renderMarkdown } from '@/utils/markdown'
import AnswerPreview from '@/components/chat/AnswerPreview.vue'

/**
 * Markdown 正文渲染
 *
 * 性能取舍：v-html 会把整段 HTML 一次性换掉，所以「复制按钮」用容器上的一次性事件委托，
 * 而不是每渲染一次就 querySelectorAll 绑一遍 listener（流式下会疯狂泄漏）。
 */
const props = defineProps({
  content: { type: String, default: '' },
  streaming: { type: Boolean, default: false },
  /** 已知原文片段：仅在已完成 Markdown 安全渲染后的文本节点内标记，不参与 HTML 拼接 */
  highlightText: { type: String, default: '' },
})

const bodyRef = ref(null)
const preview = ref(null)

/**
 * 首次挂载同步渲染（命中 markdown.js 缓存时 <0.1ms）：
 * 避免切换会话时所有气泡先以空高度挂载、下一帧才塞入 HTML 导致整页高度跳变和滚动条二次计算。
 */
const html = ref(renderMarkdown(props.content, { streaming: props.streaming }))
const sourceSelections = new Set()
let copiedTimer = null

/**
 * 流式期间每个 SSE chunk 都会触发 content 变化，逐帧全量 md.parse 是长回答卡顿的主因。
 * 用 rAF + 自适应节流：短内容跟帧刷新，长内容（>800 字）控制在 ~36ms 解析一次，兼顾丝滑与低 CPU 占用。
 */
let rafId = null
let throttleTimer = null
let lastRenderAt = 0
let pendingValue = props.content

function flushRender() {
  rafId = null
  throttleTimer = null
  lastRenderAt = performance.now()
  html.value = renderMarkdown(pendingValue, { streaming: props.streaming })
  nextTick(() => {
    bodyRef.value?.querySelectorAll('.html-artifact, .mermaid-artifact').forEach((card, index) => setArtifactView(card, sourceSelections.has(index)))
    if (props.highlightText) applyHighlight()
  })
}

function scheduleRender(value) {
  pendingValue = value
  if (rafId != null || throttleTimer != null) return
  const minInterval = value && value.length > 800 ? 36 : 0
  const elapsed = performance.now() - lastRenderAt
  if (minInterval > 0 && elapsed < minInterval) {
    throttleTimer = setTimeout(() => {
      throttleTimer = null
      rafId = requestAnimationFrame(flushRender)
    }, minInterval - elapsed)
    return
  }
  rafId = requestAnimationFrame(flushRender)
}

/**
 * 在已渲染的 DOM 里，把出现的命中文本用 <mark> 包裹。
 *
 * 只在文本节点上做纯 DOM 替换，不拼 HTML 字符串：renderMarkdown 已丢弃原始 HTML
 * token，若在这里把命中文本直接插进 v-html 的字符串，就重新打开了注入面。
 *
 * 用 TreeWalker 前序找第一个命中位置即可，命中文本本身来自知识库片段，通常是一句话，
 * 不追求跨节点与全文高亮，避免误伤代码块等结构。
 */
function applyHighlight() {
  const text = props.highlightText
  const root = bodyRef.value
  if (!root || !text.trim()) return

  const walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT, {
    acceptNode(node) {
      const parent = node.parentElement
      // 跳过代码块与语法高亮节点：命中词很可能只是片段里的普通词，包裹进 code 会破坏样式与复制
      if (parent?.closest('code, pre, .code-block, .hljs')) return NodeFilter.FILTER_REJECT
      return NodeFilter.FILTER_ACCEPT
    },
  })

  let node = walker.nextNode()
  while (node) {
    const raw = node.nodeValue
    if (raw) {
      const index = raw.indexOf(text)
      if (index >= 0) {
        const before = raw.slice(0, index)
        const match = raw.slice(index, index + text.length)
        const after = raw.slice(index + text.length)
        const frag = document.createDocumentFragment()
        if (before) frag.appendChild(document.createTextNode(before))
        const mark = document.createElement('mark')
        mark.textContent = match
        frag.appendChild(mark)
        if (after) frag.appendChild(document.createTextNode(after))
        node.parentNode?.replaceChild(frag, node)
        return
      }
    }
    node = walker.nextNode()
  }
}

onMounted(() => {
  if (props.highlightText) applyHighlight()
})

watch(
  () => props.highlightText,
  async () => {
    await nextTick()
    applyHighlight()
  },
  { flush: 'post' },
)

watch(
  () => props.content,
  (value) => {
    scheduleRender(value)
  },
)

watch(() => props.streaming, () => scheduleRender(props.content))

function setArtifactView(card, showSource) {
  const source = card.querySelector('.artifact-source')
  const stage = card.querySelector('.artifact-stage')
  const button = card.querySelector('.artifact-toggle')
  if (!source || !stage || !button) return
  source.hidden = !showSource
  stage.hidden = showSource
  button.setAttribute('aria-pressed', String(showSource))
  button.setAttribute('aria-label', showSource ? '返回 HTML 效果' : '查看 HTML 代码')
  button.title = showSource ? '效果' : '代码'
}

/** 复制代码：仅操作真实命中的那个按钮，避免每次重渲染重绑事件 */
async function onClick(event) {
  const target = event.target instanceof Element ? event.target : null
  if (!target) return
  if (target.closest('.image-open')) {
    event.preventDefault()
    const selected = target.closest('.image-open').querySelector('img')
    const images = Array.from(bodyRef.value.querySelectorAll('.md-image'))
    preview.value = { kind: 'image', index: images.indexOf(selected), images: images.map(img => ({ src: img.src, alt: img.alt })) }
    return
  }
  const toggle = target.closest('.artifact-toggle')
  if (toggle) {
    const card = toggle.closest('.html-artifact, .mermaid-artifact')
    const index = Array.from(bodyRef.value.querySelectorAll('.html-artifact, .mermaid-artifact')).indexOf(card)
    const showSource = toggle.getAttribute('aria-pressed') !== 'true'
    if (showSource) sourceSelections.add(index)
    else sourceSelections.delete(index)
    setArtifactView(card, showSource)
    return
  }
  const reload = target.closest('.artifact-reload')
  if (reload) {
    const frame = reload.closest('.html-artifact')?.querySelector('iframe')
    if (frame) frame.srcdoc = frame.srcdoc
    return
  }
  const button = target.closest('.code-copy')
  if (!button) return
  const code = button.closest('.code-block')?.querySelector('code')?.textContent || ''
  try {
    if (navigator.clipboard?.writeText) {
      await navigator.clipboard.writeText(code)
    } else {
      // http 环境下 clipboard API 不可用，降级到临时 textarea
      const area = document.createElement('textarea')
      area.value = code
      area.setAttribute('readonly', '')
      area.style.position = 'fixed'
      area.style.opacity = '0'
      document.body.appendChild(area)
      area.select()
      document.execCommand('copy')
      area.remove()
    }
    button.textContent = '已复制'
    button.classList.add('is-copied')
    clearTimeout(copiedTimer)
    copiedTimer = setTimeout(() => {
      button.textContent = '复制'
      button.classList.remove('is-copied')
    }, 2000)
  } catch {
    button.textContent = '复制失败'
  }
}

function onMediaError(event) {
  const image = event.target
  if (!(image instanceof HTMLImageElement)) return
  const card = image.closest('.media-card')
  card?.classList.add('image-failed')
  const caption = card?.querySelector('.image-caption')
  if (caption) caption.textContent = `${image.alt || '图片'} · 加载失败，点击重试查看`
}

onBeforeUnmount(() => {
  clearTimeout(copiedTimer)
  clearTimeout(throttleTimer)
  // 组件卸载时取消未触发的合帧渲染，避免对已卸载组件的状态赋值
  if (rafId != null) cancelAnimationFrame(rafId)
})
</script>

<template>
  <!-- v-html 的内容由 renderMarkdown 产出，html token 已在 renderer 层被丢弃，无原始 HTML 注入面 -->
  <div ref="bodyRef" class="md-body" @click="onClick" @error.capture="onMediaError" v-html="html"></div>
  <AnswerPreview v-if="preview" :preview="preview" @close="preview = null" />
</template>

<style scoped>
.md-body {
  min-width: 0;
  font-size: 15px;
  line-height: 1.85;
  color: var(--text);
  overflow-wrap: anywhere;
}

/* 引用片段命中词：只标记文本节点，深浅色下都清晰 */
.md-body :deep(mark) {
  background: color-mix(in srgb, var(--hit) 26%, transparent);
  color: inherit;
  border-radius: 4px;
  padding: 1px 4px;
}

/* 用 :deep 是因为节点由 v-html 注入，拿不到 scoped 属性 */
.md-body > :deep(:first-child) {
  margin-top: 0;
}

.md-body > :deep(:last-child) {
  margin-bottom: 0;
}

.md-body :deep(p) {
  margin: 0 0 16px;
}

.md-body :deep(h1),
.md-body :deep(h2),
.md-body :deep(h3),
.md-body :deep(h4) {
  margin: 26px 0 12px;
  line-height: 1.35;
  font-weight: 650;
  color: var(--text);
}

.md-body :deep(h1) { font-size: 23px; letter-spacing: -.025em; }
.md-body :deep(h2) { font-size: 20px; letter-spacing: -.02em; }
.md-body :deep(h3) { font-size: 17px; }
.md-body :deep(strong) { font-weight: 650; }

.md-body :deep(ul),
.md-body :deep(ol) {
  margin: 0 0 12px;
  padding-left: 24px;
}

.md-body :deep(li) {
  margin: 6px 0;
}

.md-body :deep(li > p) { margin: 6px 0; }
.md-body :deep(li::marker) { color: var(--text-muted); }
.md-body :deep(input[type='checkbox']) { margin-right: 6px; accent-color: var(--accent); }

.md-body :deep(blockquote) {
  margin: 12px 0;
  padding: 8px 14px;
  border-left: 3px solid var(--accent);
  border-radius: 0 var(--radius-sm) var(--radius-sm) 0;
  background: var(--bg-2);
  color: var(--text-muted);
}

.md-body :deep(a) {
  color: var(--accent);
  text-decoration: underline;
  text-underline-offset: 2px;
}

.md-body :deep(.table-scroll) {
  overflow-x: auto;
  margin: 18px 0;
  border: 1px solid var(--border);
  border-radius: 12px;
  overscroll-behavior-x: contain;
}

.md-body :deep(table) {
  width: 100%;
  min-width: 360px;
  border-collapse: collapse;
  font-size: 13.5px;
}

.md-body :deep(th),
.md-body :deep(td) {
  padding: 8px 12px;
  border-bottom: 1px solid var(--border);
  text-align: left;
}

.md-body :deep(th) {
  background: var(--bg-2);
  font-weight: 600;
}

.md-body :deep(tr:last-child td) { border-bottom: 0; }
.md-body :deep(tbody tr:hover) { background: var(--hover); }

.md-body :deep(hr) {
  margin: 18px 0;
  border: none;
  border-top: 1px solid var(--border);
}

/* 行内代码 */
.md-body :deep(code):not(.hljs) {
  padding: 1px 5px;
  border-radius: var(--radius-sm);
  background: var(--code-bg);
  border: 1px solid var(--border);
  font-family: var(--mono);
  font-size: 12.5px;
}

/* ── 代码块：语言标签 + 复制按钮 ── */
.md-body :deep(.code-block) {
  margin: 0 0 12px;
  border: 1px solid var(--border-2);
  border-radius: var(--radius-md);
  background: var(--code-bg);
  overflow: hidden;
}

.md-body :deep(.code-head) {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 5px 10px;
  border-bottom: 1px solid var(--border);
  background: var(--hover);
}

.md-body :deep(.code-lang) {
  font-family: var(--mono);
  font-size: 11px;
  letter-spacing: 0.04em;
  text-transform: uppercase;
  color: var(--text-dim);
}

.md-body :deep(.code-actions) { display: flex; align-items: center; gap: 6px; }

.md-body :deep(.code-copy) {
  padding: 4px 10px;
  border-radius: var(--radius-pill);
  border: 1px solid var(--border-2);
  background: var(--input-bg);
  color: var(--text-muted);
  font-size: 11px;
  transition: color var(--fast), border-color var(--fast);
}

.md-body :deep(.code-copy:hover) {
  color: var(--accent);
  border-color: color-mix(in srgb, var(--accent) 40%, transparent);
}

.md-body :deep(.html-artifact), .md-body :deep(.mermaid-artifact) { margin: 20px 0; border: 1px solid var(--border); border-radius: 18px; background: var(--panel-bg); }
.md-body :deep(.html-artifact .code-head), .md-body :deep(.mermaid-artifact .code-head) { padding: 10px 14px; background: var(--panel-bg); }
.md-body :deep(.artifact-label) { display: inline-flex; align-items: center; gap: 9px; font-size: 13px; font-weight: 550; }
.md-body :deep(.artifact-label > span) { font-family: var(--mono); font-size: 15px; }
.md-body :deep(.artifact-toggle), .md-body :deep(.artifact-reload) { display: inline-grid; place-items: center; min-width: 34px; min-height: 34px; padding: 4px 8px; border: 0; border-radius: 9px; background: transparent; color: var(--text-muted); font-family: var(--mono); font-size: 15px; }
.md-body :deep(.artifact-toggle:hover), .md-body :deep(.artifact-reload:hover) { background: var(--hover); color: var(--text); }
.md-body :deep(.artifact-toggle[aria-pressed='true']) { color: var(--accent); background: var(--accent-soft); }
.md-body :deep(.artifact-stage) { height: clamp(340px, 62vh, 640px); background: white; }
.md-body :deep(.mermaid-stage) { height: auto; min-height: 160px; max-height: 540px; padding: 18px; background: var(--bg-2); display: flex; align-items: center; justify-content: center; overflow: auto; }
.md-body :deep(.mermaid-svg) { width: 100%; max-width: 720px; height: auto; overflow: visible; }
.md-body :deep(.mermaid-node rect) { fill: var(--panel-bg); stroke: color-mix(in srgb, var(--accent) 42%, var(--border-2)); stroke-width: 1.5; }
.md-body :deep(.mermaid-node text) { fill: var(--text); font-size: 13px; font-weight: 550; }
.md-body :deep(.mermaid-edge) { stroke: var(--text-muted); stroke-width: 1.75; }
.md-body :deep(.mermaid-arrow-path) { fill: var(--text-muted); }
.md-body :deep(.mermaid-edge-bg) { fill: var(--bg); stroke: var(--border); stroke-width: 1; }
.md-body :deep(.mermaid-edge-label) { fill: var(--text-muted); font-size: 11.5px; }
.md-body :deep(.artifact-stage iframe) { display: block; width: 100%; height: 100%; border: 0; background: white; }
.md-body :deep(.artifact-source) { height: clamp(340px, 62vh, 640px); overflow: auto; }
.md-body :deep(.mermaid-artifact .artifact-source) { height: auto; max-height: 360px; }
.md-body :deep(.artifact-pending) { display: grid; place-items: center; height: 100%; margin: 0; padding: 24px; color: var(--text-muted); font-size: 13px; background: var(--bg-2); }
.md-body :deep(.html-artifact [hidden]), .md-body :deep(.mermaid-artifact [hidden]) { display: none !important; }
.md-body :deep(.math-inline) { display: inline-flex; align-items: baseline; padding: 0 3px; font-family: 'Cambria Math', 'Latin Modern Math', 'Times New Roman', serif; font-size: 1.04em; color: var(--text); }
.md-body :deep(.math-block) { margin: 14px 0; padding: 12px 16px; border-radius: var(--radius-md); background: var(--bg-2); border: 1px solid var(--border); overflow-x: auto; text-align: center; font-family: 'Cambria Math', 'Latin Modern Math', 'Times New Roman', serif; font-size: 1.08em; }
.md-body :deep(.math-frac) { display: inline-flex; flex-direction: column; align-items: center; vertical-align: middle; margin: 0 3px; font-size: 0.9em; line-height: 1.15; }
.md-body :deep(.math-num) { padding: 0 3px 1px; border-bottom: 1px solid currentColor; }
.md-body :deep(.math-den) { padding: 1px 3px 0; }
.md-body :deep(.math-sqrt) { display: inline-flex; align-items: baseline; }
.md-body :deep(.math-radicand) { border-top: 1px solid currentColor; padding: 0 2px; }
.md-body :deep(.math-rm) { font-style: normal; font-family: var(--sans, inherit); }
.md-body :deep(.media-card) { display: inline-flex; flex-direction: column; max-width: 100%; margin: 8px 0; border: 1px solid var(--border); border-radius: 14px; overflow: hidden; background: var(--bg-2); vertical-align: top; }
.md-body :deep(.image-open) { display: block; border: 0; padding: 0; max-width: 100%; background: transparent; cursor: zoom-in; }
.md-body :deep(.md-image) { display: block; max-width: 100%; max-height: 360px; width: auto; object-fit: contain; }
.md-body :deep(.image-caption) { padding: 8px 12px; font-size: 12px; line-height: 1.5; color: var(--text-muted); }
.md-body :deep(.image-unavailable) { font-size: 13px; color: var(--text-muted); }
.md-body :deep(.image-failed .image-open) { min-height: 60px; min-width: 160px; }
@media (max-width: 640px) {
  .md-body { font-size: 15px; line-height: 1.85; }
  .md-body :deep(h1) { font-size: 21px; }
  .md-body :deep(h2) { font-size: 19px; }
  .md-body :deep(th), .md-body :deep(td) { padding: 9px 11px; }
}

.md-body :deep(.code-copy.is-copied) {
  color: var(--ok);
  border-color: color-mix(in srgb, var(--ok) 40%, transparent);
}

.md-body :deep(pre.code-body) {
  margin: 0;
  padding: 10px 12px;
  overflow-x: auto;
}

.md-body :deep(pre.code-body code) {
  font-family: var(--mono);
  font-size: 12.5px;
  line-height: 1.6;
  background: none;
  border: none;
  padding: 0;
  color: var(--text);
}

/*
 * 语法高亮配色：不引入 hljs 主题 CSS（会产生 40+ 个硬编码色值、且只适配单一主题），
 * 改为把 hljs 的语义 token 映射到设计令牌，深浅色自动跟随。
 */
.md-body :deep(.hljs-comment),
.md-body :deep(.hljs-quote) {
  color: var(--text-dim);
  font-style: italic;
}

.md-body :deep(.hljs-keyword),
.md-body :deep(.hljs-selector-tag),
.md-body :deep(.hljs-literal),
.md-body :deep(.hljs-section),
.md-body :deep(.hljs-doctag),
.md-body :deep(.hljs-type),
.md-body :deep(.hljs-name),
.md-body :deep(.hljs-strong) {
  color: var(--accent);
  font-weight: 600;
}

.md-body :deep(.hljs-string),
.md-body :deep(.hljs-regexp),
.md-body :deep(.hljs-addition),
.md-body :deep(.hljs-attribute),
.md-body :deep(.hljs-meta .hljs-string) {
  color: var(--ok);
}

.md-body :deep(.hljs-number),
.md-body :deep(.hljs-symbol),
.md-body :deep(.hljs-bullet),
.md-body :deep(.hljs-variable),
.md-body :deep(.hljs-template-variable),
.md-body :deep(.hljs-link) {
  color: var(--warn);
}

.md-body :deep(.hljs-title),
.md-body :deep(.hljs-title.function_),
.md-body :deep(.hljs-title.class_),
.md-body :deep(.hljs-built_in),
.md-body :deep(.hljs-function) {
  color: var(--text);
  font-weight: 600;
}

.md-body :deep(.hljs-attr),
.md-body :deep(.hljs-property),
.md-body :deep(.hljs-params),
.md-body :deep(.hljs-selector-class),
.md-body :deep(.hljs-selector-id) {
  color: var(--text-muted);
}

.md-body :deep(.hljs-deletion) {
  color: var(--danger);
}

.md-body :deep(.hljs-emphasis) {
  font-style: italic;
}
</style>
