<script setup>
import { computed, ref } from 'vue'

import InterviewBadge from '@/components/interview/InterviewBadge.vue'
import RayButton from '@/components/ui/RayButton.vue'
import RayIcon from '@/components/ui/RayIcon.vue'
import { docTone } from '@/components/interview/interviewFormat'

/**
 * 选择面试素材（对应旧版 openInterviewPicker / loadInterviewDocs）
 *
 * 旧版是 overlay 弹窗；Vue 化后改成页内卡片，避免和 AppLayout 的层级争抢，
 * 也顺带修掉了旧版「只能选 READY 文档但看不到为什么不能选」的问题。
 */
const props = defineProps({
  docs: { type: Array, default: () => [] },
  loading: { type: Boolean, default: false },
  error: { type: String, default: '' },
  starting: { type: Boolean, default: false },
})

const emit = defineEmits(['start', 'refresh'])

const selectedId = ref(null)
/** 是否连未就绪的文档一起展示：后端不给失败原因，至少让用户看见它们存在 */
const showAll = ref(false)

const visibleDocs = computed(() =>
  props.docs.filter((doc) => showAll.value || doc.status === 'READY'),
)

const selected = computed(() => props.docs.find((doc) => doc.id === selectedId.value) || null)
const canStart = computed(() => Boolean(selected.value) && !props.starting)

function docTitle(doc) {
  return doc.title || doc.fileName || `文档 #${doc.id}`
}

function pick(doc) {
  if (doc.status !== 'READY') return
  selectedId.value = doc.id
}

/** 键盘可达：listbox 语义下用方向键切换（空格/回车由 keydown 覆盖） */
function move(step) {
  const list = visibleDocs.value
  if (!list.length) return
  const index = list.findIndex((doc) => doc.id === selectedId.value)
  const next = (index + step + list.length) % list.length
  pick(list[next])
}

function start() {
  if (!selected.value) return
  emit('start', { id: selected.value.id, title: docTitle(selected.value) })
}
</script>

<template>
  <section class="picker glass" aria-labelledby="interview-picker-title">
    <header class="head">
      <div>
        <h2 id="interview-picker-title" class="title">发起模拟面试</h2>
        <p class="desc">
          从本人知识库任选一篇文档作为面试素材（通常选「简历」类笔记），
          面试官会读取全文并进行 5~8 题对话式面试。
        </p>
      </div>
      <label class="toggle">
        <input v-model="showAll" type="checkbox" />
        <span>显示未就绪文档</span>
      </label>
    </header>

    <p v-if="loading" class="state" role="status">文档加载中…</p>

    <div v-else-if="error" class="state error" role="alert">
      <span>加载失败：{{ error }}</span>
      <RayButton size="sm" @click="emit('refresh')">重试</RayButton>
    </div>

    <p v-else-if="!visibleDocs.length" class="state">
      {{ docs.length ? '暂无就绪文档，可勾选「显示未就绪文档」查看进度' : '知识库暂无可用于面试的文档，请先上传' }}
    </p>

    <ul
      v-else
      class="doc-list"
      role="listbox"
      aria-label="面试素材文档"
      @keydown.down.prevent="move(1)"
      @keydown.up.prevent="move(-1)"
    >
      <li
        v-for="doc in visibleDocs"
        :key="doc.id"
        class="doc-item"
        :class="{ selected: doc.id === selectedId, disabled: doc.status !== 'READY' }"
        role="option"
        :aria-selected="doc.id === selectedId"
        :aria-disabled="doc.status !== 'READY'"
        :tabindex="doc.status === 'READY' ? 0 : -1"
        @click="pick(doc)"
        @keydown.enter.prevent="pick(doc)"
        @keydown.space.prevent="pick(doc)"
      >
        <span class="dp-icon"><RayIcon name="file-text" :size="16" /></span>
        <span class="dp-main">
          <span class="dp-name">{{ docTitle(doc) }}</span>
          <span class="dp-meta">
            {{ doc.tag || '无标签' }} · {{ doc.chunkCount || 0 }} 片段 · #{{ doc.id }}
          </span>
        </span>
        <InterviewBadge :tone="docTone(doc.status)">{{ doc.status || 'UNKNOWN' }}</InterviewBadge>
      </li>
    </ul>

    <footer class="actions">
      <RayButton variant="primary" :disabled="!canStart" :loading="starting" @click="start">
        {{ starting ? '发起中…' : '开始面试' }}
      </RayButton>
      <span class="hint">{{ selected ? `已选择：${docTitle(selected)}` : '请先选择一篇素材文档' }}</span>
    </footer>
  </section>
</template>

<style scoped>
.picker {
  flex: none;
  display: grid;
  gap: var(--space-3);
  max-width: 748px;
  width: 100%;
  margin: 0 auto;
  padding: var(--space-4);
  border-radius: var(--radius-lg);
  box-shadow: var(--shadow-lv1);
}

.head {
  display: flex;
  gap: var(--space-3);
  align-items: flex-start;
  justify-content: space-between;
  flex-wrap: wrap;
}

.title {
  font-size: 15px;
  font-weight: 650;
}

.desc {
  margin-top: 6px;
  font-size: 12px;
  line-height: 1.7;
  color: var(--text-muted);
  max-width: 60ch;
}

.toggle {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  color: var(--text-muted);
  cursor: pointer;
}

.doc-list {
  list-style: none;
  display: grid;
  gap: 8px;
  max-height: 320px;
  overflow: auto;
}

.doc-item {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 10px 12px;
  border: 1px solid var(--border-2);
  border-radius: var(--radius-md);
  background: var(--bg-3);
  cursor: pointer;
  transition: border-color var(--fast), background var(--fast);
}

.doc-item:hover {
  border-color: var(--accent);
  background: var(--accent-soft);
}

.doc-item.selected {
  border-color: var(--accent);
  background: var(--accent-soft);
  box-shadow: 0 0 0 1px var(--accent);
}

.doc-item:focus-visible {
  box-shadow: var(--focus-ring);
  outline: none;
}

.doc-item.disabled {
  cursor: not-allowed;
  opacity: 0.6;
}

.dp-icon {
  width: 32px;
  height: 32px;
  flex: none;
  border-radius: var(--radius-sm);
  background: var(--input-bg);
  border: 1px solid var(--border-2);
  display: grid;
  place-items: center;
}

.dp-main {
  display: grid;
  min-width: 0;
  flex: 1;
}

.dp-name {
  font-size: 13px;
  font-weight: 600;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.dp-meta {
  margin-top: 2px;
  font-size: 11px;
  color: var(--text-dim);
}

.state {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 18px 0;
  justify-content: center;
  font-size: 13px;
  color: var(--text-dim);
}

.state.error {
  color: var(--danger);
}

.actions {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
}

.hint {
  font-size: 12px;
  color: var(--text-dim);
}
</style>
