<script setup>
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { useRouter } from 'vue-router'

import RayIcon from '@/components/ui/RayIcon.vue'
import MarkdownBody from '@/components/chat/MarkdownBody.vue'
import { toast } from '@/composables/useToast'
import { useChatStore } from '@/stores/chat'

/**
 * 分片抽屉（对话流引用卡片的落点）
 *
 * 契约里 store.openChunk(documentId, chunkId, hitText) 只写定位信息，
 * 真正的加载在这里：面板可见时才请求 /documents/{id}/chunks。
 * chunkId 命中会滚动 + 高亮，hitText 会在片段内部再做一次词级高亮。
 */
const props = defineProps({
  doc: { type: Object, default: null },
  chunks: { type: Array, default: () => [] },
  loading: { type: Boolean, default: false },
  error: { type: String, default: '' },
  activeChunkId: { type: [Number, String], default: null },
  highlightText: { type: String, default: '' },
  /** 每次打开/重新定位时变化的计数，用于触发滚动 */
  nonce: { type: Number, default: 0 },
})

const emit = defineEmits(['close', 'retry'])

const router = useRouter()
const chat = useChatStore()

const bodyRef = ref(null)
const closeRef = ref(null)
const searchKeyword = ref('')
const copiedChunkId = ref(null)
let copyTimer = null

const hitIndex = computed(() => props.chunks.findIndex((item) => item.chunkId === props.activeChunkId))

const filteredChunks = computed(() => {
  const kw = searchKeyword.value.trim().toLowerCase()
  if (!kw) return props.chunks
  return props.chunks.filter((chunk) => {
    const text = String(chunk?.content || '').toLowerCase()
    const indexStr = `#${chunk?.chunkIndex ?? ''}`
    return text.includes(kw) || indexStr.includes(kw)
  })
})

async function copyChunk(chunk) {
  const text = String(chunk?.content || '').trim()
  if (!text) return
  try {
    await navigator.clipboard.writeText(text)
    copiedChunkId.value = chunk.chunkId
    clearTimeout(copyTimer)
    copyTimer = setTimeout(() => {
      copiedChunkId.value = null
    }, 1500)
    toast.success(`已复制片段 #${chunk.chunkIndex}`)
  } catch {
    toast.error('复制失败，请手动选中复制')
  }
}

function askAboutCurrentDoc() {
  if (!props.doc?.id) return
  chat.reset()
  chat.setMode('kb')
  chat.setScopeTag(`document:${props.doc.id}`)
  emit('close')
  router.push({ name: 'kb' })
  toast.info(`已锁定《${props.doc.title || props.doc.fileName || `文档 #${props.doc.id}`}》作为提问范围`)
}

/** 打开抽屉前的焦点元素：关闭时归还（评审 P1：Esc 关抽屉后焦点曾掉到 body） */
let lastFocused = null

watch(
  () => props.doc?.id,
  async (id, oldId) => {
    searchKeyword.value = ''
    if (!id) return
    if (!oldId) lastFocused = document.activeElement
    await nextTick()
    // 打开面板时给键盘用户一个焦点落点（Esc 才收得到）
    closeRef.value?.focus()
  },
)

/**
 * 把命中位置滚进可视区
 *
 * 关键：滚的是 `<mark>`（命中的那句话），不是整个分片。
 * 分片动辄比面板视口还高，滚整个分片（此前的 scrollIntoView + block:'center'）只保证
 * 分片本身居中，里面的高亮词仍可能在视口外 —— 用户仍要自己往下翻，这正是之前的体验问题。
 *
 * 另外两点：
 *  - 高亮由 MarkdownBody 在 v-html 渲染后的下一帧插入（TreeWalker 包 <mark>），
 *    所以这里要重试几帧等它就位，拿不到再退回滚整个分片。
 *  - 用容器自身的 scrollTop 计算，不用 scrollIntoView：后者会连带滚动页面上其他
 *    可滚动祖先（抽屉是 teleport 到 body 的），也没有必要。
 */
function scrollToHit(attempt = 0) {
  const container = bodyRef.value
  if (!container) return
  const hit = container.querySelector('.chunk.hit')
  const mark = hit?.querySelector('mark') || null
  // 分片或高亮还没渲染出来：再等一帧，最多等 8 帧（约 130ms）后按现状滚
  if ((!hit || !mark) && attempt < 8) {
    requestAnimationFrame(() => scrollToHit(attempt + 1))
    return
  }
  if (!hit) return

  const target = mark || hit
  const delta = target.getBoundingClientRect().top - container.getBoundingClientRect().top
  // 落在视口上三分之一处，而不是正中：高亮通常只是一句话，下方留出正文更好接着读
  const top = container.scrollTop + delta - container.clientHeight / 3
  container.scrollTo({ top: Math.max(top, 0), behavior: 'smooth' })
}

// 命中定位：nonce 在每次分片加载完成后自增，同一个分片被重复引用也能重新滚动过去
watch(
  () => props.nonce,
  async () => {
    if (!props.doc) return
    await nextTick()
    scrollToHit()
  },
)

/** Esc 关闭：抽屉是模态层，键盘用户必须能退出（监听挂在抽屉自身，focus 在内部才收得到） */
function onKeydown(event) {
  if (event.key === 'Escape') emit('close')
}

onBeforeUnmount(() => {
  clearTimeout(copyTimer)
  lastFocused?.focus?.()
  lastFocused = null
})
</script>

<template>
  <Teleport to="body">
    <div v-if="doc" class="mask" role="presentation" @click.self="emit('close')">
      <aside class="drawer" role="dialog" aria-modal="true" aria-labelledby="chunk-drawer-title" @keydown="onKeydown">
        <header class="drawer-head">
          <div class="head-main">
            <h2 id="chunk-drawer-title" class="title">{{ doc.title || doc.fileName || `文档 #${doc.id}` }}</h2>
            <p class="meta">
              <span class="doc-id">#{{ doc.id }}</span>
              <span v-if="doc.tag" class="tag">{{ doc.tag }}</span>
              <span v-if="!loading">{{ chunks.length }} 个分片</span>
              <span v-if="hitIndex >= 0" class="hit-tip">命中第 {{ hitIndex + 1 }} 个分片</span>
            </p>
          </div>
          <div class="head-actions">
            <button
              v-if="doc.id && !loading && chunks.length"
              type="button"
              class="ask-doc-btn"
              title="锁定该文档作为问答范围并打开知识库对话"
              @click="askAboutCurrentDoc"
            >
              就此文档提问
            </button>
            <button ref="closeRef" class="close" type="button" aria-label="关闭分片面板" title="关闭 (Esc)" @click="emit('close')">
              <RayIcon name="close" :size="16" />
            </button>
          </div>
        </header>

        <div v-if="!loading && !error && chunks.length > 1" class="drawer-search">
          <RayIcon name="search" :size="13" class="search-icon" />
          <input
            v-model="searchKeyword"
            type="search"
            class="search-input"
            placeholder="在分片中搜索关键词…"
            aria-label="在分片中搜索关键词"
          />
          <span v-if="searchKeyword.trim()" class="search-count">
            {{ filteredChunks.length }} / {{ chunks.length }}
          </span>
          <button
            v-if="searchKeyword"
            type="button"
            class="search-clear"
            aria-label="清空搜索"
            @click="searchKeyword = ''"
          >
            <RayIcon name="close" :size="12" />
          </button>
        </div>

        <div ref="bodyRef" class="drawer-body">
          <div v-if="loading" class="loading" role="status">
            <span class="spinner" aria-hidden="true"></span> 正在读取分片…
          </div>

          <div v-else-if="error" class="state error" role="alert">
            <p class="state-title">分片加载失败</p>
            <p class="state-desc">{{ error }}</p>
            <button class="retry" type="button" @click="emit('retry')">重试</button>
          </div>

          <p v-else-if="!chunks.length" class="state">该文档还没有可用分片，可能仍在解析或解析失败。</p>

          <p v-else-if="!filteredChunks.length" class="state">
            没有匹配「{{ searchKeyword.trim() }}」的分片
          </p>

          <article
            v-for="chunk in filteredChunks"
            v-else
            :key="chunk.chunkId"
            class="chunk"
            :class="{ hit: chunk.chunkId === activeChunkId }"
            :aria-current="chunk.chunkId === activeChunkId ? 'true' : undefined"
          >
            <header class="chunk-head">
              <span>片段 #{{ chunk.chunkIndex }}</span>
              <span v-if="chunk.chunkId === activeChunkId" class="hit-flag">命中</span>
              <span class="chunk-id sr-only">片段标识 {{ chunk.chunkId }}</span>
              <button
                type="button"
                class="chunk-copy-btn"
                :title="`复制片段 #${chunk.chunkIndex}`"
                @click="copyChunk(chunk)"
              >
                <RayIcon :name="copiedChunkId === chunk.chunkId ? 'check' : 'copy'" :size="12" />
                <span>{{ copiedChunkId === chunk.chunkId ? '已复制' : '复制' }}</span>
              </button>
            </header>
            <MarkdownBody
              class="chunk-body"
              :content="chunk.content"
              :highlight-text="searchKeyword.trim() || (chunk.chunkId === activeChunkId ? highlightText : '')"
            />
          </article>
        </div>
      </aside>
    </div>
  </Teleport>
</template>

<style scoped>
.mask {
  position: fixed;
  inset: 0;
  z-index: var(--z-overlay);
  display: flex;
  justify-content: flex-end;
  background: color-mix(in srgb, var(--text) 38%, transparent);
  animation: ray-fade-in var(--fast) both;
}

.drawer {
  width: min(720px, 100%);
  height: 100%;
  display: flex;
  flex-direction: column;
  background: var(--panel-bg);
  border-left: 1px solid var(--border-2);
  box-shadow: var(--shadow-lv3);
  animation: ray-drawer-in var(--base) both;
}

@keyframes ray-drawer-in {
  from { transform: translateX(24px); opacity: 0.4; }
  to { transform: translateX(0); opacity: 1; }
}

.drawer-head {
  flex: none;
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--space-3);
  padding: var(--space-4) var(--space-5);
  border-bottom: 1px solid var(--border);
}

.head-main {
  min-width: 0;
}

.head-actions {
  flex: none;
  display: inline-flex;
  align-items: center;
  gap: 8px;
}

.ask-doc-btn {
  height: 28px;
  padding: 0 10px;
  border-radius: var(--radius-pill);
  border: 1px solid color-mix(in srgb, var(--accent) 35%, var(--border));
  background: var(--accent-soft);
  color: var(--accent);
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
  transition: all var(--fast);
}

.ask-doc-btn:hover {
  background: color-mix(in srgb, var(--accent) 18%, var(--panel-bg));
}

.drawer-search {
  flex: none;
  display: flex;
  align-items: center;
  gap: 8px;
  margin: 10px var(--space-5) 0;
  padding: 0 10px;
  height: 32px;
  border-radius: var(--radius-md);
  border: 1px solid var(--border);
  background: var(--input-bg);
}

.drawer-search:focus-within {
  border-color: var(--accent);
}

.search-icon {
  color: var(--text-dim);
  flex: none;
}

.search-input {
  flex: 1;
  min-width: 0;
  border: none;
  background: transparent;
  color: var(--text);
  font-size: 12.5px;
  outline: none;
}

.search-count {
  font-size: 11px;
  color: var(--text-dim);
  font-family: var(--mono);
}

.search-clear {
  display: inline-grid;
  place-items: center;
  width: 20px;
  height: 20px;
  border-radius: var(--radius-sm);
  color: var(--text-dim);
}

.search-clear:hover {
  background: var(--hover);
  color: var(--text);
}

.title {
  font-size: 15px;
  font-weight: 650;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.meta {
  margin-top: 4px;
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-2);
  font-size: 11px;
  color: var(--text-dim);
}

.meta .tag {
  padding: 1px 7px;
  border-radius: var(--radius-pill);
  background: var(--accent-soft);
  color: var(--accent);
}

.meta .doc-id {
  font-family: var(--mono);
}

.hit-tip {
  color: var(--hit);
  font-weight: 600;
}

.close {
  flex: none;
  /* 图标是 block 元素，方形按钮用 flex 保证居中 */
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 30px;
  height: 30px;
  border-radius: var(--radius-sm);
  color: var(--text-muted);
}

.close:hover {
  background: var(--hover);
  color: var(--text);
}

.drawer-body {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: var(--space-4) var(--space-5) var(--space-6);
  display: grid;
  align-content: start;
  gap: var(--space-3);
}

.loading {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  padding: var(--space-6) 0;
  font-size: 13px;
  color: var(--text-dim);
}

.spinner {
  width: 14px;
  height: 14px;
  border-radius: 50%;
  border: 2px solid currentColor;
  border-top-color: transparent;
  animation: ray-spin 0.7s linear infinite;
}

.state {
  font-size: 13px;
  color: var(--text-dim);
  padding: var(--space-5) 0;
  line-height: 1.7;
}

.state.error .state-title {
  color: var(--danger);
  font-weight: 600;
}

.state.error .state-desc {
  margin-top: 4px;
  font-size: 12px;
}

.retry {
  margin-top: var(--space-3);
  height: 30px;
  padding: 0 12px;
  border-radius: var(--radius-md);
  border: 1px solid var(--border-2);
  background: var(--input-bg);
  color: var(--text-muted);
  font-size: 12px;
}

.chunk {
  padding: var(--space-3) var(--space-4);
  border-radius: var(--radius-md);
  border: 1px solid var(--border);
  background: var(--input-bg);
}

/* 命中分片：--hit 定位语言（--warn 回归纯警告语义，见 tokens.css） */
.chunk.hit {
  border-color: color-mix(in srgb, var(--hit) 55%, transparent);
  background: color-mix(in srgb, var(--hit) 8%, var(--input-bg));
  box-shadow: 0 0 0 3px color-mix(in srgb, var(--hit) 14%, transparent);
}

.chunk-head {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  font-size: 11px;
  color: var(--text-dim);
}

.hit-flag {
  padding: 1px 7px;
  border-radius: var(--radius-pill);
  color: var(--hit);
  background: var(--hit-soft);
  font-weight: 600;
}

.chunk-id {
  margin-left: auto;
  font-family: var(--mono);
}

.chunk-copy-btn {
  margin-left: auto;
  display: inline-flex;
  align-items: center;
  gap: 4px;
  height: 22px;
  padding: 0 8px;
  border-radius: var(--radius-pill);
  border: 1px solid var(--border);
  background: var(--panel-bg);
  color: var(--text-muted);
  font-size: 11px;
  cursor: pointer;
  transition: all var(--fast);
}

.chunk-copy-btn:hover {
  color: var(--accent);
  border-color: color-mix(in srgb, var(--accent) 40%, var(--border));
}

.chunk-body {
  margin-top: var(--space-2);
  font-size: 13px;
  line-height: 1.75;
  white-space: pre-wrap;
  word-break: break-word;
}

/* 注意：命中高亮的样式在 MarkdownBody 里（.md-body :deep(mark)）。
   高亮节点由 TreeWalker 运行时插进 v-html 内容，拿不到本组件的 scoped 属性，
   在这里写 .mark 是选不中的（曾遗留过一条无效的 .mark 规则）。 */

@media (max-width: 640px) {
  .drawer-head {
    padding: var(--space-3) var(--space-4);
  }

  .drawer-body {
    padding: var(--space-3) var(--space-4) max(var(--space-5), env(safe-area-inset-bottom));
  }
}
</style>
