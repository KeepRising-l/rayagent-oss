<script setup>
import { computed, onBeforeUnmount, ref } from 'vue'
import RayIcon from '@/components/ui/RayIcon.vue'

const props = defineProps({
  trace: { type: Object, default: null },
  timings: { type: Object, default: null },
  streaming: { type: Boolean, default: false },
  defaultExpanded: { type: Boolean, default: false },
})

const ROUTE_LABELS = {
  DIRECT: '直答',
  KNOWLEDGE: '知识库检索',
  AGENT: 'ReAct 工具',
  AUTO: '自动路由',
  CLARIFY: '范围澄清',
}

const TOOL_LABELS = {
  web_search: '联网检索',
  web_fetch: '读取网页',
  memory_save: '保存记忆',
  rag_search: '知识库检索',
  kb_read_neighbor: '精读上下文',
}

const PHASE_LABELS = {
  queued: '排队',
  routing: '路由判断',
  preparing: '上下文准备',
  summarizing: '记忆整理',
  retrieving: '检索知识库',
  generating: '模型生成',
  thinking: '模型思考',
  answering: '生成回答',
  tool_preparing: '准备工具',
}

const TIMING_ITEMS = [
  ['routingMs', '路由'],
  ['preparationMs', '准备/检索'],
  ['firstContentMs', '首字响应'],
  ['totalMs', '总耗时'],
]

const STATUS_LABELS = {
  COMPLETED: '已完成',
  FAILED: '执行失败',
  CANCELLED: '已中止',
}

const REASON_LABELS = {
  COMPLETED: '正常完成',
  CANCELLED: '用户停止生成',
  MODEL_CALL_LIMIT: '达到模型调用次数上限',
  TOOL_CALL_LIMIT: '达到工具调用次数上限',
  TIME_LIMIT: '超过总耗时预算',
  TIMEOUT: '模型服务响应超时',
  CONTEXT_LIMIT: '超出上下文窗口预算',
  STREAM_ERROR: '模型流式传输异常',
  STEP_ERROR: '执行步骤异常',
  EXECUTION_ERROR: '请求执行失败',
}

function formatDuration(ms) {
  if (typeof ms !== 'number' || !Number.isFinite(ms) || ms < 0) return ''
  return ms < 1000 ? `${Math.round(ms)}ms` : `${(ms / 1000).toFixed(2)}s`
}

const expanded = ref(props.defaultExpanded)
const copied = ref(false)
let copyTimer = null

onBeforeUnmount(() => clearTimeout(copyTimer))

const routeLabel = computed(() => {
  const code = String(props.trace?.route || '').toUpperCase()
  return ROUTE_LABELS[code] || code || ''
})

const toolChips = computed(() => {
  const list = Array.isArray(props.trace?.tools) ? props.trace.tools : []
  const counts = new Map()
  for (const raw of list) {
    if (!raw) continue
    counts.set(raw, (counts.get(raw) || 0) + 1)
  }
  return Array.from(counts.entries()).map(([name, count]) => ({
    name,
    label: TOOL_LABELS[name] || name,
    count,
  }))
})

const phaseLabels = computed(() => {
  const list = Array.isArray(props.trace?.phases) ? props.trace.phases : []
  return list.map((phase) => PHASE_LABELS[phase] || phase)
})

const validTimings = computed(() => {
  const src = props.timings
  if (!src || typeof src !== 'object') return []
  return TIMING_ITEMS
    .map(([key, label]) => ({ key, label, value: src[key], text: formatDuration(src[key]) }))
    .filter((item) => item.text)
})

const totalDurationText = computed(() => formatDuration(props.timings?.totalMs))

const execution = computed(() => {
  const raw = props.trace?.execution
  return raw && typeof raw === 'object' ? raw : null
})

const statusInfo = computed(() => {
  const exec = execution.value
  if (!exec?.status) return null
  const status = String(exec.status).toUpperCase()
  const stopCode = exec.stopReason ? String(exec.stopReason).toUpperCase() : ''
  const terminalCode = exec.terminalReason ? String(exec.terminalReason).toUpperCase() : ''
  const isCircuitBroken = Boolean(stopCode) || terminalCode === 'CONTEXT_LIMIT' || terminalCode === 'TIMEOUT'
  const tone = status === 'FAILED' ? (isCircuitBroken ? 'warn' : 'danger') : 'ok'
  const badge = stopCode ? '预算熔断' : (STATUS_LABELS[status] || status)
  const reasonKey = stopCode || terminalCode
  const reason = reasonKey && reasonKey !== status ? (REASON_LABELS[reasonKey] || reasonKey) : ''
  return { status, badge, reason, tone }
})

const budgetChips = computed(() => {
  const exec = execution.value
  if (!exec) return []
  const items = []
  if (typeof exec.modelCalls === 'number') {
    const cap = typeof exec.maxModelCalls === 'number' && exec.maxModelCalls > 0 ? `/${exec.maxModelCalls}` : ''
    items.push({ key: 'modelCalls', text: `模型调用 ${exec.modelCalls}${cap}` })
  }
  if (typeof exec.toolCalls === 'number' && (exec.toolCalls > 0 || (typeof exec.maxToolCalls === 'number' && exec.maxToolCalls > 0))) {
    const cap = typeof exec.maxToolCalls === 'number' && exec.maxToolCalls > 0 ? `/${exec.maxToolCalls}` : ''
    items.push({ key: 'toolCalls', text: `工具调用 ${exec.toolCalls}${cap}` })
  }
  if (typeof exec.reportedTotalTokens === 'number' && (exec.reportedTotalTokens > 0 || (exec.usageCalls || 0) > 0)) {
    items.push({ key: 'tokens', text: `Token ${exec.reportedTotalTokens.toLocaleString('en-US')}` })
  }
  if (typeof exec.retrievedChunks === 'number') {
    const rt = formatDuration(exec.retrievalMs)
    items.push({ key: 'retrieved', text: rt ? `检索命中 ${exec.retrievedChunks} 条 (${rt})` : `检索命中 ${exec.retrievedChunks} 条` })
  }
  return items
})

const hasData = computed(() => {
  if (props.streaming) return false
  return Boolean(
    routeLabel.value ||
    (props.trace?.tools && props.trace.tools.length > 0) ||
    props.trace?.requestId ||
    execution.value ||
    validTimings.value.length > 0,
  )
})

const summaryText = computed(() => {
  const parts = ['执行轨迹']
  if (statusInfo.value && statusInfo.value.status === 'FAILED') {
    parts.push(statusInfo.value.reason || statusInfo.value.badge)
  }
  if (routeLabel.value) parts.push(routeLabel.value)
  const exec = execution.value
  if (typeof exec?.modelCalls === 'number' && exec.modelCalls > 0) {
    parts.push(`模型 ×${exec.modelCalls}`)
  }
  const toolCount = typeof exec?.toolCalls === 'number' ? exec.toolCalls : (props.trace?.tools?.length || 0)
  if (toolCount > 0) parts.push(`工具 ×${toolCount}`)
  if (typeof exec?.retrievedChunks === 'number') {
    parts.push(`命中 ${exec.retrievedChunks} 条`)
  }
  if (typeof exec?.reportedTotalTokens === 'number' && exec.reportedTotalTokens > 0) {
    parts.push(`${exec.reportedTotalTokens.toLocaleString('en-US')} tokens`)
  }
  if (totalDurationText.value) parts.push(totalDurationText.value)
  return parts.join(' · ')
})

async function copyRequestId() {
  const id = props.trace?.requestId
  if (!id) return
  try {
    if (navigator?.clipboard?.writeText) {
      await navigator.clipboard.writeText(id)
    }
    copied.value = true
    clearTimeout(copyTimer)
    copyTimer = setTimeout(() => {
      copied.value = false
    }, 2000)
  } catch {
    /* ignore clipboard permission failure */
  }
}
</script>

<template>
  <div v-if="hasData" class="trace-panel">
    <button
      type="button"
      class="trace-toggle"
      :aria-expanded="expanded"
      @click="expanded = !expanded"
    >
      <RayIcon name="cpu" :size="13" />
      <span class="trace-summary">{{ summaryText }}</span>
      <RayIcon :name="expanded ? 'chevron-up' : 'chevron-down'" :size="13" />
    </button>

    <div v-if="expanded" class="trace-body">
      <div v-if="statusInfo" class="trace-row">
        <span class="trace-label">终态</span>
        <span class="trace-value">
          <span class="trace-chip" :class="statusInfo.tone">{{ statusInfo.badge }}</span>
          <span v-if="statusInfo.reason" class="trace-reason">{{ statusInfo.reason }}</span>
        </span>
      </div>

      <div v-if="routeLabel" class="trace-row">
        <span class="trace-label">路由</span>
        <span class="trace-value">
          <span class="trace-chip accent">{{ routeLabel }}</span>
          <span v-if="trace?.routeReason" class="trace-reason">{{ trace.routeReason }}</span>
        </span>
      </div>

      <div v-if="phaseLabels.length" class="trace-row">
        <span class="trace-label">流程</span>
        <span class="trace-value trace-phases">{{ phaseLabels.join(' → ') }}</span>
      </div>

      <div v-if="budgetChips.length" class="trace-row">
        <span class="trace-label">治理</span>
        <span class="trace-value">
          <span v-for="item in budgetChips" :key="item.key" class="trace-chip">
            {{ item.text }}
          </span>
        </span>
      </div>

      <div class="trace-row">
        <span class="trace-label">工具</span>
        <span class="trace-value">
          <template v-if="toolChips.length">
            <span v-for="tool in toolChips" :key="tool.name" class="trace-chip">
              {{ tool.label }}<template v-if="tool.count > 1"> ×{{ tool.count }}</template>
            </span>
          </template>
          <span v-else class="trace-empty">无</span>
        </span>
      </div>

      <div v-if="validTimings.length" class="trace-row">
        <span class="trace-label">耗时</span>
        <span class="trace-value">
          <span v-for="item in validTimings" :key="item.key" class="trace-chip">
            {{ item.label }} {{ item.text }}
          </span>
        </span>
      </div>

      <div v-if="trace?.requestId" class="trace-row">
        <span class="trace-label">请求 ID</span>
        <span class="trace-value">
          <code class="trace-id">{{ trace.requestId }}</code>
          <button
            type="button"
            class="trace-copy"
            :aria-label="copied ? '已复制请求 ID' : '复制请求 ID'"
            @click="copyRequestId"
          >
            <RayIcon :name="copied ? 'check' : 'copy'" :size="12" />
            <span>{{ copied ? '已复制' : '复制' }}</span>
          </button>
        </span>
      </div>
    </div>
  </div>
</template>

<style scoped>
.trace-panel {
  margin-top: 10px;
}

.trace-toggle {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 26px;
  padding: 0 10px;
  border-radius: var(--radius-pill);
  border: 1px solid var(--border);
  background: var(--bg-2);
  color: var(--text-dim);
  font-size: 12px;
  transition: color var(--fast), border-color var(--fast), background var(--fast);
}

.trace-toggle:hover {
  color: var(--text-muted);
  border-color: var(--border-2);
  background: var(--bg-3);
}

.trace-summary {
  white-space: nowrap;
}

.trace-body {
  margin-top: 8px;
  padding: 10px 12px;
  border-radius: var(--radius-md);
  border: 1px solid var(--border);
  background: var(--bg-2);
  display: flex;
  flex-direction: column;
  gap: 6px;
  font-size: 12px;
}

.trace-row {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  line-height: 1.5;
}

.trace-label {
  flex: none;
  width: 48px;
  color: var(--text-dim);
}

.trace-value {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  min-width: 0;
  color: var(--text-muted);
}

.trace-chip {
  display: inline-flex;
  align-items: center;
  padding: 1px 8px;
  border-radius: var(--radius-pill);
  border: 1px solid var(--border);
  background: var(--panel-bg);
  color: var(--text-muted);
  font-size: 11.5px;
}

.trace-chip.accent {
  color: var(--accent);
  border-color: color-mix(in srgb, var(--accent) 28%, var(--border));
  background: var(--accent-soft);
}

.trace-chip.ok {
  color: var(--success, #16a34a);
  border-color: color-mix(in srgb, var(--success, #16a34a) 28%, var(--border));
  background: color-mix(in srgb, var(--success, #16a34a) 10%, transparent);
}

.trace-chip.warn {
  color: var(--warning, #d97706);
  border-color: color-mix(in srgb, var(--warning, #d97706) 35%, var(--border));
  background: color-mix(in srgb, var(--warning, #d97706) 12%, transparent);
}

.trace-chip.danger {
  color: var(--danger, #dc2626);
  border-color: color-mix(in srgb, var(--danger, #dc2626) 35%, var(--border));
  background: color-mix(in srgb, var(--danger, #dc2626) 12%, transparent);
}

.trace-reason,
.trace-phases {
  color: var(--text-muted);
}

.trace-empty {
  color: var(--text-dim);
}

.trace-id {
  font-family: var(--mono);
  font-size: 11.5px;
  color: var(--text-muted);
  word-break: break-all;
}

.trace-copy {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  height: 22px;
  padding: 0 8px;
  border-radius: var(--radius-pill);
  border: 1px solid var(--border);
  background: var(--panel-bg);
  color: var(--text-dim);
  font-size: 11px;
  transition: color var(--fast), border-color var(--fast);
}

.trace-copy:hover {
  color: var(--accent);
  border-color: color-mix(in srgb, var(--accent) 30%, var(--border));
}
</style>
