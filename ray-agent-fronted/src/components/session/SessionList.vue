<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'

import RayButton from '@/components/ui/RayButton.vue'
import RayIcon from '@/components/ui/RayIcon.vue'
import RayInput from '@/components/ui/RayInput.vue'
import { useSessionStore } from '@/stores/session'

/**
 * 会话侧边栏：搜索 / 状态筛选 / 选中高亮 / 归档 / 删除
 *
 * 数据与筛选状态都在 stores/session，本组件只管渲染和交互，
 * 这样对话流模块改标题（patch）时侧边栏会自动跟着更新。
 */
const store = useSessionStore()
const route = useRoute()

const FILTERS = [
  { key: 'active', label: '进行中' },
  { key: 'archived', label: '已归档' },
  { key: 'all', label: '全部' },
]

const listRef = ref(null)
/** 行内二次确认：{ id, action }；旧版用 confirm()，这里改成行内确认，不打断操作流 */
const pending = ref(null)
/** 正在请求后端的那一条，期间禁用该行按钮，防重复提交 */
const busyId = ref(null)
let pendingTimer = null

const editingId = ref(null)
const editingTitle = ref('')
const renameInputRef = ref(null)

async function startRename(item) {
  cancelConfirm()
  editingId.value = item.id
  editingTitle.value = titleOf(item)
  await nextTick()
  const el = Array.isArray(renameInputRef.value) ? renameInputRef.value[0] : renameInputRef.value
  el?.focus?.()
  el?.select?.()
}

function cancelRename() {
  editingId.value = null
  editingTitle.value = ''
}

async function saveRename(item) {
  if (busyId.value === item.id) return
  const next = editingTitle.value.trim()
  if (!next || next === titleOf(item)) {
    cancelRename()
    return
  }
  busyId.value = item.id
  try {
    const ok = await store.rename(item.id, next)
    if (ok) cancelRename()
  } finally {
    busyId.value = null
  }
}

async function onUnarchive(item) {
  if (busyId.value === item.id) return
  busyId.value = item.id
  try {
    await store.unarchive(item.id)
  } finally {
    busyId.value = null
  }
}

onMounted(() => {
  if (!store.loaded || store.error) store.load()
  // 直接输 URL / 刷新时侧边栏也要有高亮，所以初次挂载按路由同步一次
  store.setCurrent(route.params.sessionId)
})

// 浏览器前进后退、别的模块 push 到别的会话时，以路由为准同步高亮
watch(
  () => route.params.sessionId,
  (id) => store.setCurrent(id),
)

// 组件卸载时清掉定时器，避免它在已销毁的组件上改状态
onBeforeUnmount(() => clearTimeout(pendingTimer))

const firstLoading = computed(() => store.loading && store.items.length === 0)

const emptyText = computed(() => {
  if (store.keyword.trim()) return `没有匹配「${store.keyword.trim()}」的会话`
  if (store.filter === 'archived') return '暂无已归档会话'
  if (store.filter === 'active') return '暂无会话'
  return '暂无会话'
})

/* ── 展示辅助 ── */

function titleOf(item) {
  return item.title || '未命名会话'
}

function isArchived(item) {
  return item.status === 'ARCHIVED'
}

/**
 * 是否面试会话
 *
 * 面试并入知识库模式后，它就是一条 kb 会话、混在同一个列表里，
 * 光看标题（"模拟面试 · 我的简历"）还不够醒目，给个徽章便于一眼分辨。
 */
function isInterview(item) {
  return String(item.applicationType || '').toLowerCase() === 'interview'
}

function isCurrent(item) {
  return store.currentId != null && String(store.currentId) === String(item.id)
}

function timestampOf(item) {
  return item.updatedAt || item.createdAt || ''
}

/** 当天零点，用于算"几天前"（不能用毫秒差，否则同一天下午和上午会算成 1 天前） */
function startOfDay(date) {
  return new Date(date.getFullYear(), date.getMonth(), date.getDate()).getTime()
}

function pad(value) {
  return String(value).padStart(2, '0')
}

/**
 * 复用单例 DateTimeFormat + 时间戳结果缓存：
 * 点击侧边栏切换会话时 currentId 变化会触发列表重渲染，若每项每次都调 date.toLocaleString('zh-CN', { hour12: false })
 * 会在主线程反复实例化 Intl.DateTimeFormat，50 条会话就要卡 15~25ms。
 */
const ABS_FMT =
  typeof Intl !== 'undefined' && Intl.DateTimeFormat
    ? new Intl.DateTimeFormat('zh-CN', {
        year: 'numeric',
        month: '2-digit',
        day: '2-digit',
        hour: '2-digit',
        minute: '2-digit',
        second: '2-digit',
        hour12: false,
      })
    : null

const REL_CACHE = new Map()
const ABS_CACHE = new Map()
let relCacheDay = 0

/** 相对时间：今天 14:05 / 昨天 / x 天前 / 更早显示日期 */
function relTime(value) {
  if (!value) return '—'
  const now = new Date()
  const todayStart = startOfDay(now)
  if (todayStart !== relCacheDay) {
    REL_CACHE.clear()
    relCacheDay = todayStart
  }
  const cached = REL_CACHE.get(value)
  if (cached !== undefined) return cached

  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return String(value)
  const clock = `${pad(date.getHours())}:${pad(date.getMinutes())}`
  const days = Math.round((todayStart - startOfDay(date)) / 86400000)
  let result
  if (days <= 0) result = `今天 ${clock}`
  else if (days === 1) result = '昨天'
  else if (days < 30) result = `${days} 天前`
  else {
    const sameYear = date.getFullYear() === now.getFullYear()
    const day = `${date.getMonth() + 1}月${date.getDate()}日`
    result = sameYear ? day : `${date.getFullYear()}年${day}`
  }
  if (REL_CACHE.size >= 500) REL_CACHE.clear()
  REL_CACHE.set(value, result)
  return result
}

/** 悬停标题查看完整时间（相对时间说不清"具体几点"） */
function absoluteTime(value) {
  if (!value) return ''
  const cached = ABS_CACHE.get(value)
  if (cached !== undefined) return cached
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return String(value)
  const result = ABS_FMT ? ABS_FMT.format(date) : date.toLocaleString('zh-CN', { hour12: false })
  if (ABS_CACHE.size >= 500) ABS_CACHE.clear()
  ABS_CACHE.set(value, result)
  return result
}

function ariaLabel(item) {
  const parts = [`打开会话：${titleOf(item)}`, relTime(timestampOf(item))]
  if (isArchived(item)) parts.push('已归档')
  return parts.join('，')
}

/* ── 交互 ── */

function open(item) {
  store.open(item.id)
}

function pendingAction(item) {
  return pending.value && String(pending.value.id) === String(item.id) ? pending.value.action : null
}

function askConfirm(item, action) {
  clearTimeout(pendingTimer)
  pending.value = { id: item.id, action }
  // 3 秒内没确认就自动收起：确认态长期停留会让误点变成真正的删除
  pendingTimer = setTimeout(() => (pending.value = null), 3000)
}

function cancelConfirm() {
  clearTimeout(pendingTimer)
  pending.value = null
}

async function confirmPending(item) {
  const action = pendingAction(item)
  cancelConfirm()
  if (!action) return
  busyId.value = item.id
  try {
    if (action === 'delete') {
      await store.remove(item.id)
    } else {
      await store.archive(item.id)
    }
  } finally {
    busyId.value = null
  }
}

/** 列表内的方向键导航：Tab 之外给键盘用户一条"上下切会话"的快捷路径 */
function onListKeydown(event) {
  const buttons = Array.from(listRef.value?.querySelectorAll('.session-open') ?? [])
  if (!buttons.length) return
  const index = buttons.indexOf(document.activeElement)
  if (event.key === 'ArrowDown') {
    event.preventDefault()
    buttons[(index + 1 + buttons.length) % buttons.length].focus()
  } else if (event.key === 'ArrowUp') {
    event.preventDefault()
    buttons[(index - 1 + buttons.length) % buttons.length].focus()
  } else if (event.key === 'Home') {
    event.preventDefault()
    buttons[0].focus()
  } else if (event.key === 'End') {
    event.preventDefault()
    buttons[buttons.length - 1].focus()
  }
}
</script>

<template>
  <section class="session-panel" aria-label="会话列表">
    <RayInput
      class="search"
      size="sm"
      label="搜索会话"
      placeholder="搜索历史对话..."
      autocomplete="off"
      :model-value="store.keyword"
      @update:model-value="store.setKeyword"
    >
      <template #prefix><RayIcon name="search" :size="14" /></template>
      <template #suffix>
        <button
          v-if="store.keyword"
          class="search-clear"
          type="button"
          aria-label="清空搜索关键字"
          title="清空"
          @click="store.setKeyword('')"
        >
          <RayIcon name="close" :size="14" />
        </button>
      </template>
    </RayInput>

    <div class="tabs" role="group" aria-label="按状态筛选会话">
      <button
        v-for="item in FILTERS"
        :key="item.key"
        class="tab"
        type="button"
        :class="{ active: store.filter === item.key }"
        :aria-pressed="store.filter === item.key"
        @click="store.setFilter(item.key)"
      >
        {{ item.label }}
      </button>
    </div>

    <!-- 错误态：toast 会消失，这里再留一条常驻提示 + 重试入口 -->
    <div v-if="store.error" class="error-box" role="alert">
      <span class="error-text">{{ store.error }}</span>
      <RayButton size="sm" variant="ghost" :loading="store.loading" @click="store.load()">重试</RayButton>
    </div>

    <p class="sr-only" role="status">
      {{ store.loading ? '正在加载会话列表' : `共 ${store.filtered.length} 条会话` }}
    </p>

    <div
      ref="listRef"
      class="list-scroll"
      :aria-busy="store.loading ? 'true' : 'false'"
      @keydown="onListKeydown"
    >
      <!-- 骨架只在首次加载出现；之后的刷新保留旧列表，避免整块闪动 -->
      <div v-if="firstLoading" class="skeleton" aria-hidden="true">
        <span v-for="n in 4" :key="n" class="sk-row"></span>
      </div>

      <ul v-else-if="store.filtered.length" class="session-list">
        <li
          v-for="item in store.filtered"
          :key="item.id"
          class="session-item"
          :class="{ 'is-current': isCurrent(item), 'is-archived': isArchived(item) }"
        >
          <div v-if="editingId === item.id" class="rename-row" @click.stop>
            <input
              ref="renameInputRef"
              v-model="editingTitle"
              type="text"
              class="rename-input"
              maxlength="60"
              aria-label="编辑会话标题"
              @keydown.enter.prevent="saveRename(item)"
              @keydown.esc.prevent="cancelRename"
            />
            <button
              type="button"
              class="s-act confirm"
              :disabled="busyId === item.id"
              title="保存标题"
              @click="saveRename(item)"
            >
              保存
            </button>
            <button
              type="button"
              class="s-act"
              :disabled="busyId === item.id"
              title="取消编辑"
              @click="cancelRename"
            >
              取消
            </button>
          </div>

          <template v-else>
            <button
              class="session-open"
              type="button"
              :aria-current="isCurrent(item) ? 'true' : undefined"
              :aria-label="ariaLabel(item)"
              @click="open(item)"
            >
              <span class="s-title">{{ titleOf(item) }}</span>
              <span class="s-sub">
                <time class="s-time" :datetime="timestampOf(item)" :title="absoluteTime(timestampOf(item))">
                  {{ relTime(timestampOf(item)) }}
                </time>
                <span v-if="isInterview(item)" class="s-badge is-interview">面试</span>
                <span v-if="isArchived(item)" class="s-badge">归档</span>
              </span>
            </button>

            <div class="s-actions">
              <template v-if="pendingAction(item)">
                <button
                  class="s-act confirm"
                  :class="{ danger: pendingAction(item) === 'delete' }"
                  type="button"
                  :disabled="busyId === item.id"
                  :aria-label="`确认${pendingAction(item) === 'delete' ? '删除' : '归档'}会话 ${titleOf(item)}`"
                  @click="confirmPending(item)"
                >
                  {{ busyId === item.id ? '处理中…' : '确认' }}
                </button>
                <button
                  class="s-act"
                  type="button"
                  :disabled="busyId === item.id"
                  aria-label="取消本次操作"
                  @click="cancelConfirm()"
                >
                  取消
                </button>
              </template>

              <template v-else>
                <button
                  class="s-act"
                  type="button"
                  :disabled="busyId === item.id"
                  :aria-label="`重命名会话 ${titleOf(item)}`"
                  title="重命名"
                  @click="startRename(item)"
                >
                  <RayIcon name="edit" :size="13" />
                </button>
                <button
                  v-if="isArchived(item)"
                  class="s-act"
                  type="button"
                  :disabled="busyId === item.id"
                  :aria-label="`恢复已归档会话 ${titleOf(item)}`"
                  title="取消归档（恢复到进行中）"
                  @click="onUnarchive(item)"
                >
                  <RayIcon name="refresh" :size="13" />
                </button>
                <button
                  v-else
                  class="s-act"
                  type="button"
                  :disabled="busyId === item.id"
                  :aria-label="`归档会话 ${titleOf(item)}`"
                  title="归档"
                  @click="askConfirm(item, 'archive')"
                >
                  <RayIcon name="archive" :size="14" />
                </button>
                <button
                  class="s-act danger"
                  type="button"
                  :disabled="busyId === item.id"
                  :aria-label="`删除会话 ${titleOf(item)}`"
                  title="删除"
                  @click="askConfirm(item, 'delete')"
                >
                  <RayIcon name="close" :size="14" />
                </button>
              </template>
            </div>
          </template>
        </li>
      </ul>

      <!-- 有错误且一条数据都没拿到时只留错误框，避免"加载失败"和"暂无会话"同时出现 -->
      <p v-else-if="!store.error" class="empty" role="status">{{ emptyText }}</p>
    </div>
  </section>
</template>

<style scoped>
.session-panel {
  display: flex;
  flex-direction: column;
  gap: 10px;
  /* 撑满 AppLayout 的 .session-slot，让搜索框和筛选条固定、只有列表滚动 */
  height: 100%;
  min-height: 0;
}

/* 列宽很窄，搜索框内的放大镜图标再收一点 */
.search :deep(.ray-field-box) {
  padding: 0 8px;
}

.search-clear {
  display: inline-flex;
  align-items: center;
  padding: 3px;
  border-radius: var(--radius-sm);
  color: var(--text-dim);
}

.search-clear:hover {
  color: var(--text);
  background: var(--hover);
}

/* ── 状态筛选：分段控件 ── */
.tabs {
  display: flex;
  gap: 2px;
  padding: 2px;
  border-radius: var(--radius-md);
  background: var(--hover);
}

.tab {
  flex: 1;
  height: 26px;
  border-radius: var(--radius-sm);
  font-size: 12px;
  color: var(--text-muted);
  transition: background var(--fast), color var(--fast);
}

.tab:hover {
  color: var(--text);
}

.tab.active {
  background: var(--panel-bg);
  color: var(--accent);
  font-weight: 600;
  box-shadow: var(--shadow-lv1);
}

/* ── 错误态 ── */
.error-box {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  padding: 6px 6px 6px 10px;
  border-radius: var(--radius-md);
  border: 1px solid color-mix(in srgb, var(--danger) 32%, transparent);
  background: color-mix(in srgb, var(--danger) 10%, transparent);
}

.error-text {
  font-size: 12px;
  line-height: 1.5;
  color: var(--danger);
  overflow-wrap: anywhere;
}

/* ── 列表 ── */
.list-scroll {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
}

.session-list {
  list-style: none;
  display: grid;
  gap: 2px;
}

.session-item {
  display: flex;
  align-items: center;
  gap: 2px;
  border-radius: var(--radius-md);
  transition: background var(--fast);
  content-visibility: auto;
  contain-intrinsic-size: 0 46px;
}

.session-item:hover {
  background: var(--hover);
}

/* 选中项：Gemini 风格的纯净容器底与左侧强调微条 */
.session-item.is-current {
  background: var(--bg-3);
  box-shadow: inset 3px 0 0 var(--accent);
}

.session-open {
  flex: 1;
  min-width: 0;
  display: grid;
  gap: 2px;
  padding: 7px 8px;
  border-radius: var(--radius-md);
  text-align: left;
}

.s-title {
  font-size: 13px;
  color: var(--text);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.session-item.is-current .s-title {
  color: var(--accent);
  font-weight: 600;
}

.session-item.is-archived .s-title {
  color: var(--text-muted);
}

.s-sub {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 11px;
  color: var(--text-dim);
}

.s-badge {
  padding: 0 6px;
  border-radius: var(--radius-pill);
  border: 1px solid var(--border-2);
  background: var(--input-bg);
  font-size: 10px;
  color: var(--text-muted);
}

/* 面试会话标识：用 accent 描边与文字，和「归档」的灰底区分开 */
.s-badge.is-interview {
  border-color: color-mix(in srgb, var(--accent) 45%, transparent);
  background: color-mix(in srgb, var(--accent) 12%, transparent);
  color: var(--accent);
}

/* ── 行内操作 ── */
.s-actions {
  flex: none;
  display: flex;
  align-items: center;
  gap: 2px;
  padding-right: 4px;
  /* 默认收起，避免一列小图标喧宾夺主；键盘聚焦时 :focus-within 会把它显出来 */
  opacity: 0;
  transition: opacity var(--fast);
}

.session-item:hover .s-actions,
.session-item:focus-within .s-actions,
.session-item.is-current .s-actions {
  opacity: 1;
}

/* 触屏没有 hover，按钮必须常显，否则点不到 */
@media (hover: none) {
  .s-actions {
    opacity: 1;
  }
}

.s-act {
  /* 行内既有文字按钮（确认/取消）也有图标按钮（归档/删除），统一 flex 居中 */
  display: inline-flex;
  align-items: center;
  justify-content: center;
  height: 22px;
  min-width: 22px;
  padding: 0 5px;
  border-radius: var(--radius-sm);
  font-size: 11px;
  color: var(--text-dim);
  transition: background var(--fast), color var(--fast);
}

.s-act:hover:not(:disabled) {
  background: var(--active);
  color: var(--text);
}

.s-act:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.s-act.danger:hover:not(:disabled) {
  color: var(--danger);
}

.s-act.confirm {
  color: var(--accent);
  font-weight: 600;
}

.s-act.confirm.danger {
  color: var(--danger);
}

.rename-row {
  flex: 1;
  display: flex;
  align-items: center;
  gap: 4px;
  padding: 6px 6px;
  min-width: 0;
}

.rename-input {
  flex: 1;
  min-width: 0;
  height: 24px;
  padding: 0 7px;
  border-radius: var(--radius-sm);
  border: 1px solid var(--accent);
  background: var(--input-bg);
  color: var(--text);
  font-size: 12px;
  outline: none;
}

/* ── 空态 / 骨架 ── */
.empty {
  padding: 16px 8px;
  text-align: center;
  font-size: 12px;
  line-height: 1.6;
  color: var(--text-dim);
}

.skeleton {
  display: grid;
  gap: 6px;
}

.sk-row {
  display: block;
  height: 42px;
  border-radius: var(--radius-md);
  background: var(--hover);
  animation: sk-pulse calc(var(--slow) * 2) var(--ease) infinite alternate;
}

@keyframes sk-pulse {
  from {
    opacity: 0.5;
  }
  to {
    opacity: 1;
  }
}
</style>
