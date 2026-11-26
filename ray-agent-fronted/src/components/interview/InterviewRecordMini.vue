<script setup>
import { computed, ref } from 'vue'

import { INTERVIEW_STATUS_TEXT, statusTone } from '@/api/interview'
import InterviewBadge from '@/components/interview/InterviewBadge.vue'
import { formatTime } from '@/components/interview/interviewFormat'
import RayIcon from '@/components/ui/RayIcon.vue'

/**
 * 侧边栏面试记录精简版（知识库模式的「面试记录」页签内容）
 *
 * 为什么只做「精简」：窄栏 250px 放不下报告摘录，也放不下
 * 「继续 / 结束 / 重新生成 / 看报告」四联按钮 —— 挤进去必然误点。
 * 所以一条记录只留一个点击区域：进行中 emit resume、其余 emit open，
 * 两者都由外层（AppSidebar）跳到该记录对应的会话 —— 面试会话本身就是 kb 会话，
 * 进去能读到完整对话；报告在对话页横幅上有一键入口。
 * 状态判定用 status + reportStatus 两个字段，与后端保持一致。
 *
 * 数据不由本组件拉取：records / loading / error 都由外层（AppSidebar）用
 * useInterviewStore().loadRecords() 提供（切到本页签时才拉），这里只负责渲染与抛事件。
 */
const props = defineProps({
  records: { type: Array, required: true },
  loading: { type: Boolean, default: false },
  error: { type: String, default: '' },
  /** 当前正在面试 / 正在看报告的那条，用于高亮 */
  activeId: { type: [Number, String], default: null },
})

/** 事件只带 id：外层按 id 去 store 里取记录（避免把可变对象抛来抛去） */
const emit = defineEmits(['refresh', 'open', 'resume', 'delete'])

/** all | IN_PROGRESS | COMPLETED：不加「报告失败」一档，失败态在行内用徽标点出来更省地方 */
const FILTERS = [
  { key: 'all', label: '全部' },
  { key: 'IN_PROGRESS', label: '进行中' },
  { key: 'COMPLETED', label: '已完成' },
]

const filter = ref('all')

const counts = computed(() => ({
  all: props.records.length,
  IN_PROGRESS: props.records.filter((item) => item.status === 'IN_PROGRESS').length,
  COMPLETED: props.records.filter((item) => item.status === 'COMPLETED').length,
}))

const filtered = computed(() =>
  filter.value === 'all' ? props.records : props.records.filter((item) => item.status === filter.value),
)

function docName(item) {
  return item.documentTitle || '素材文档'
}

function statusText(status) {
  return INTERVIEW_STATUS_TEXT[status] || status || '未知'
}

/** 报告失败看 reportStatus */
function reportFailed(item) {
  return item.reportStatus === 'FAILED'
}

function isActive(item) {
  return props.activeId != null && String(props.activeId) === String(item.id)
}

/** 第二行小字：进行中给开始时间，已完成给结束时间（没有 finishedAt 时退回开始时间） */
function timeLabel(item) {
  if (item.status === 'IN_PROGRESS') return `开始 ${formatTime(item.createdAt)}`
  return `完成 ${formatTime(item.finishedAt || item.createdAt)}`
}

/**
 * 主点击按状态分派：
 * 进行中 → 继续作答；其余（已完成，含报告失败）→ 查看报告。
 * 报告失败不在这里直接触发重新生成：重写报告会覆盖旧内容，报告页有二次确认要交代后果。
 */
function primaryOf(item) {
  return item.status === 'IN_PROGRESS' ? 'resume' : 'open'
}

const PRIMARY_TEXT = {
  open: '查看报告',
  resume: '继续作答',
}

function onPrimary(item) {
  const action = primaryOf(item)
  if (action === 'resume') emit('resume', item.id)
  else emit('open', item.id)
}
</script>

<template>
  <section class="rec-panel" aria-labelledby="interview-mini-title">
    <header class="panel-head">
      <h2 id="interview-mini-title" class="panel-title">
        <RayIcon name="graduation" :size="14" />
        <span class="panel-title-text">面试记录</span>
      </h2>
      <button
        class="icon-btn"
        type="button"
        :disabled="loading"
        :aria-busy="loading ? 'true' : 'false'"
        aria-label="刷新面试记录"
        title="刷新"
        @click="emit('refresh')"
      >
        <RayIcon name="refresh" :size="14" />
      </button>
    </header>

    <div class="filters" role="group" aria-label="按状态筛选面试记录">
      <button
        v-for="item in FILTERS"
        :key="item.key"
        class="chip"
        type="button"
        :class="{ active: filter === item.key }"
        :aria-pressed="filter === item.key"
        :aria-label="`${item.label}，共 ${counts[item.key]} 条`"
        @click="filter = item.key"
      >
        <span>{{ item.label }}</span>
        <span class="n">{{ counts[item.key] }}</span>
      </button>
    </div>

    <!-- 加载态：只在一条都没有时占位，刷新时保留旧列表避免闪动 -->
    <p v-if="loading && !records.length" class="state" role="status">加载中…</p>

    <div v-else-if="error" class="state error" role="alert">
      <span class="state-text">加载失败：{{ error }}</span>
      <button class="retry" type="button" @click="emit('refresh')">重试</button>
    </div>

    <p v-else-if="!records.length" class="state">还没有面试记录</p>

    <p v-else-if="!filtered.length" class="state">当前筛选下没有记录</p>

    <ul v-else class="rec-list" :aria-busy="loading ? 'true' : 'false'">
      <li v-for="item in filtered" :key="item.id" class="rec-item" :class="{ 'is-active': isActive(item) }">
        <button
          class="rec-open"
          type="button"
          :aria-current="isActive(item) ? 'true' : undefined"
          :aria-label="`第 ${item.id} 场面试，素材《${docName(item)}》，${statusText(item.status)}${
            reportFailed(item) ? '，报告生成失败' : ''
          }，${timeLabel(item)}，点击${PRIMARY_TEXT[primaryOf(item)]}`"
          @click="onPrimary(item)"
        >
          <span class="rec-line">
            <span class="rec-id">#{{ item.id }}</span>
            <span class="rec-name" :title="docName(item)">{{ docName(item) }}</span>
            <InterviewBadge :tone="statusTone(item.status)">{{ statusText(item.status) }}</InterviewBadge>
          </span>
          <span class="rec-sub">
            <InterviewBadge v-if="reportFailed(item)" tone="bad">报告失败</InterviewBadge>
            <span class="rec-time">{{ timeLabel(item) }}</span>
          </span>
        </button>
        <button
          class="rec-del"
          type="button"
          :aria-label="`删除第 ${item.id} 场面试记录`"
          title="删除面试记录"
          @click.stop="emit('delete', item.id)"
        >
          <RayIcon name="trash" :size="13" />
        </button>
      </li>
    </ul>
  </section>
</template>

<style scoped>
.rec-panel {
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
  height: 100%;
  min-height: 0;
  /* 窄栏硬约束：不许有任何一行把 250px 撑破 */
  max-width: 100%;
  overflow: hidden;
}

/* ── 标题 + 刷新 ── */
.panel-head {
  flex: none;
  display: flex;
  align-items: center;
  gap: var(--space-2);
}

.panel-title {
  flex: 1;
  min-width: 0;
  display: flex;
  align-items: center;
  gap: 5px;
  font-size: 13px;
  font-weight: 650;
}

.panel-title-text {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.icon-btn {
  flex: none;
  display: grid;
  place-items: center;
  width: 24px;
  height: 24px;
  border-radius: var(--radius-sm);
  color: var(--text-dim);
  transition: background var(--fast), color var(--fast), opacity var(--fast);
}

.icon-btn:hover:not(:disabled) {
  background: var(--hover);
  color: var(--text);
}

.icon-btn:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

/* ── 状态筛选 chip ── */
.filters {
  flex: none;
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-1);
}

.chip {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  max-width: 100%;
  height: 22px;
  padding: 0 9px;
  border-radius: var(--radius-pill);
  border: 1px solid var(--border-2);
  background: var(--input-bg);
  color: var(--text-muted);
  font-size: 11px;
  white-space: nowrap;
  transition: color var(--fast), border-color var(--fast), background var(--fast);
}

.chip:hover {
  color: var(--accent);
  border-color: color-mix(in srgb, var(--accent) 40%, transparent);
}

.chip.active {
  background: var(--accent-soft);
  border-color: color-mix(in srgb, var(--accent) 34%, transparent);
  color: var(--accent);
  font-weight: 600;
}

.n {
  font-size: 10px;
  opacity: 0.8;
}

/* ── 记录列表 ── */
.rec-list {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  list-style: none;
  display: grid;
  align-content: start;
  gap: 2px;
}

.rec-item {
  display: flex;
  align-items: center;
  gap: 2px;
  border-radius: var(--radius-md);
  transition: background var(--fast);
}

.rec-item:hover {
  background: var(--hover);
}

/* 当前面试 / 当前报告：左侧强调条，深浅色主题下都看得清 */
.rec-item.is-active {
  background: var(--accent-soft);
  box-shadow: inset 2px 0 0 var(--accent);
}

.rec-open {
  flex: 1;
  min-width: 0;
  display: grid;
  gap: 2px;
  padding: 6px 8px;
  border-radius: var(--radius-md);
  text-align: left;
}

.rec-line {
  display: flex;
  align-items: center;
  gap: 5px;
  min-width: 0;
}

.rec-id {
  flex: none;
  font-family: var(--mono);
  font-size: 10px;
  color: var(--text-dim);
}

.rec-item.is-active .rec-id {
  color: var(--accent);
}

.rec-name {
  flex: 1;
  min-width: 0;
  font-size: 12px;
  color: var(--text);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.rec-item.is-active .rec-name {
  color: var(--accent);
  font-weight: 600;
}

.rec-sub {
  display: flex;
  align-items: center;
  gap: 5px;
  min-width: 0;
  font-size: 10px;
  color: var(--text-dim);
}

.rec-time {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.rec-del {
  flex: none;
  display: grid;
  place-items: center;
  width: 22px;
  height: 22px;
  margin-right: 4px;
  border-radius: var(--radius-sm);
  color: var(--text-dim);
  opacity: 0;
  transition: opacity var(--fast), color var(--fast), background var(--fast);
}

.rec-item:hover .rec-del,
.rec-item:focus-within .rec-del {
  opacity: 1;
}

.rec-del:hover {
  color: var(--danger);
  background: color-mix(in srgb, var(--danger) 12%, transparent);
}

/* ── 状态块 ── */
.state {
  flex: 1;
  display: grid;
  align-content: center;
  justify-items: center;
  gap: var(--space-2);
  padding: var(--space-4) var(--space-2);
  font-size: 11px;
  line-height: 1.6;
  color: var(--text-dim);
  text-align: center;
  overflow-wrap: anywhere;
}

.state.error {
  color: var(--danger);
}

.state-text {
  overflow-wrap: anywhere;
}

.retry {
  height: 24px;
  padding: 0 10px;
  border-radius: var(--radius-sm);
  border: 1px solid var(--border-2);
  background: var(--input-bg);
  color: var(--text-muted);
  font-size: 11px;
  transition: color var(--fast), border-color var(--fast);
}

.retry:hover {
  color: var(--accent);
  border-color: color-mix(in srgb, var(--accent) 40%, transparent);
}
</style>
