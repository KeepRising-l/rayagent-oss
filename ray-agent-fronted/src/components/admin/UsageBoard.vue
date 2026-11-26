<script setup>
import { computed } from 'vue'

import RayButton from '@/components/ui/RayButton.vue'
import { USAGE_DAY_OPTIONS, useAdminStore } from '@/stores/admin'
import { fmtDay, fmtNum } from '@/utils/format'

/**
 * 用量看板
 *
 * 图表用原生 div + flex 高度模拟条形图（不引入图表库）：
 * 每根柱子是三层 flex 子元素，高度按自身占"当日最大值"的比例设置，
 * 这样同一根柱子里 Prompt / Completion / Total 的相对关系也能被看出来。
 */
const admin = useAdminStore()

/** 排行榜默认取前 10 名，超过这个数表格就没有可读性了 */
const TOP_N = 10

const summary = computed(() => admin.usageSummary || {})
const windowLabel = computed(() => admin.usageDays === 1 ? '今天' : `近 ${admin.usageDays} 天`)

const daily = computed(() => {
  // 后端按日期倒序返回（最新在前），图表 x 轴需要正序；表格保持倒序
  return [...admin.usageDaily].sort((a, b) => String(a.day || '').localeCompare(String(b.day || '')))
})

/** 图表共用一根比例尺：取"单日 total_tokens 的最大值"，否则 Total 永远顶格、看不到差异 */
const chartMax = computed(() => {
  const values = daily.value.map((row) => Number(row.total_tokens) || 0)
  return Math.max(1, ...values)
})

/** 柱子内部再分一层：用当日 total 作为 100%，让 prompt/completion 的比例可见 */
function barHeight(value) {
  const ratio = (Number(value) || 0) / chartMax.value
  // 下限 2%：有数据但极小的那天也要留一条可见的线，不能高度为 0 让人以为没数据
  return `${Math.max(ratio * 100, 2)}%`
}

function innerHeight(value, row) {
  const total = Number(row.total_tokens) || 0
  if (!total) return '0%'
  return `${((Number(value) || 0) / total) * 100}%`
}

const ranking = computed(() => admin.usageByUser.slice(0, TOP_N))

const rankMax = computed(() => {
  const values = ranking.value.map((row) => Number(row.total_tokens) || 0)
  return Math.max(1, ...values)
})

function rankWidth(value) {
  return `${Math.max(((Number(value) || 0) / rankMax.value) * 100, 2)}%`
}

const isEmpty = computed(
  () => !admin.usageLoading && !admin.usageError && !daily.value.length && !ranking.value.length,
)

function onDaysChange(event) {
  admin.loadUsage(Number(event.target.value))
}
</script>

<template>
  <section class="panel-body" aria-label="用量看板">
    <!-- 工具条 -->
    <div class="toolbar">
      <label class="field field-inline">
        <span class="field-label">统计窗口</span>
        <select class="control control-sm" :value="admin.usageDays" aria-label="选择统计天数" @change="onDaysChange">
          <option v-for="option in USAGE_DAY_OPTIONS" :key="option" :value="option">{{ option === 1 ? '今天' : `近 ${option} 天` }}</option>
        </select>
      </label>
      <RayButton size="sm" variant="primary" :loading="admin.usageLoading" @click="admin.loadUsage()">
        刷新
      </RayButton>
      <span class="toolbar-hint">{{ windowLabel }} · 数据实时聚合，无缓存</span>
    </div>

    <p v-if="admin.usageError" class="state error" role="alert">{{ admin.usageError }}</p>

    <!-- 汇总卡片 -->
    <div class="stat-cards">
      <div class="stat-card">
        <span class="stat-label">总 Token</span>
        <span class="stat-value">{{ fmtNum(summary.total_tokens) }}</span>
        <span class="stat-sub">{{ windowLabel }}</span>
      </div>
      <div class="stat-card">
        <span class="stat-label">问答次数</span>
        <span class="stat-value">{{ fmtNum(summary.call_count) }}</span>
        <span class="stat-sub">usage_record 条数</span>
      </div>
      <div class="stat-card">
        <span class="stat-label">活跃用户</span>
        <span class="stat-value">{{ fmtNum(summary.active_users) }}</span>
        <span class="stat-sub">窗口内去重</span>
      </div>
      <div class="stat-card">
        <span class="stat-label">Prompt Token</span>
        <span class="stat-value">{{ fmtNum(summary.prompt_tokens) }}</span>
        <span class="stat-sub">输入侧</span>
      </div>
      <div class="stat-card">
        <span class="stat-label">Completion Token</span>
        <span class="stat-value">{{ fmtNum(summary.completion_tokens) }}</span>
        <span class="stat-sub">输出侧</span>
      </div>
    </div>

    <!-- 按日趋势 -->
    <h3 class="section-title">按日趋势</h3>
    <div v-if="admin.usageLoading" class="state">加载中…</div>
    <div v-else-if="isEmpty" class="state">窗口内暂无用量数据</div>
    <template v-else>
      <ul class="legend" aria-hidden="true">
        <li><i class="dot prompt"></i>Prompt</li>
        <li><i class="dot completion"></i>Completion</li>
        <li class="legend-total">柱高 = 当日 Total Token 占窗口峰值的比例</li>
      </ul>
      <!-- 条形图对读屏无意义，用 aria-hidden 隐藏，数值以表格为准 -->
      <div class="chart" aria-hidden="true">
        <div v-for="row in daily" :key="row.day" class="chart-col">
          <div class="bar-track">
            <div class="bar" :style="{ height: barHeight(row.total_tokens) }">
              <div class="bar-seg prompt" :style="{ height: innerHeight(row.prompt_tokens, row) }"></div>
              <div class="bar-seg completion" :style="{ height: innerHeight(row.completion_tokens, row) }"></div>
            </div>
          </div>
          <span class="chart-label">{{ fmtDay(row.day).slice(5) }}</span>
        </div>
      </div>

      <div class="table-scroll">
        <table class="data-table">
          <caption class="sr-only">按日用量明细</caption>
          <thead>
            <tr>
              <th scope="col">日期</th>
              <th scope="col">Prompt</th>
              <th scope="col">Completion</th>
              <th scope="col">Total</th>
              <th scope="col">次数</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="row in admin.usageDaily" :key="row.day">
              <td class="nowrap">{{ fmtDay(row.day) }}</td>
              <td>{{ fmtNum(row.prompt_tokens) }}</td>
              <td>{{ fmtNum(row.completion_tokens) }}</td>
              <td class="strong">{{ fmtNum(row.total_tokens) }}</td>
              <td>{{ fmtNum(row.call_count) }}</td>
            </tr>
          </tbody>
        </table>
      </div>
    </template>

    <!-- 用户排行 -->
    <h3 class="section-title">用户排行 Top {{ TOP_N }}</h3>
    <div v-if="admin.usageLoading" class="state">加载中…</div>
    <div v-else-if="!ranking.length" class="state">窗口内暂无用户用量</div>
    <div v-else class="table-scroll">
      <table class="data-table">
        <caption class="sr-only">用量最高的前 {{ TOP_N }} 位用户</caption>
        <thead>
          <tr>
            <th scope="col">名次</th>
            <th scope="col">用户</th>
            <th scope="col">Total</th>
            <th scope="col">占比</th>
            <th scope="col">Prompt</th>
            <th scope="col">Completion</th>
            <th scope="col">次数</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="(row, index) in ranking" :key="row.user_id">
            <td class="mono">{{ index + 1 }}</td>
            <!-- 后端 byUser 已 LEFT JOIN sys_user 带出 username；
                 用户被删或缺失时回落到「用户#id」，不留空白格 -->
            <td>
              <span class="strong">{{ row.username || `用户#${row.user_id}` }}</span>
              <span class="mono dim"> #{{ row.user_id }}</span>
            </td>
            <td class="strong">{{ fmtNum(row.total_tokens) }}</td>
            <td class="rank-cell">
              <div class="rank-track">
                <div class="rank-bar" :style="{ width: rankWidth(row.total_tokens) }"></div>
              </div>
            </td>
            <td>{{ fmtNum(row.prompt_tokens) }}</td>
            <td>{{ fmtNum(row.completion_tokens) }}</td>
            <td>{{ fmtNum(row.call_count) }}</td>
          </tr>
        </tbody>
      </table>
    </div>

    <p class="note">
      今天从零点开始统计；近 7 / 14 / 30 天均包含今天，按服务器日期计算。
    </p>
  </section>
</template>

<style scoped>
.panel-body {
  display: grid;
  gap: 12px;
  align-content: start;
}

.toolbar {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-end;
  gap: 10px;
}

.toolbar-hint {
  font-size: 11px;
  color: var(--text-dim);
  padding-bottom: 8px;
}

.field {
  display: grid;
  gap: 5px;
  min-width: 0;
}

.field-label {
  font-size: 11px;
  color: var(--text-dim);
}

.control {
  height: 34px;
  min-width: 130px;
  padding: 0 10px;
  border: 1px solid var(--border-2);
  border-radius: var(--radius-md);
  background: var(--input-bg);
  color: var(--text);
  font-size: 13px;
}

.control:focus-visible {
  border-color: var(--accent);
  box-shadow: var(--focus-ring);
}

/* ── 汇总卡片 ── */
.stat-cards {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(150px, 1fr));
  gap: 10px;
}

.stat-card {
  display: grid;
  gap: 3px;
  padding: 12px 14px;
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  background: var(--input-bg);
  box-shadow: var(--shadow-lv1);
}

.stat-label {
  font-size: 11px;
  color: var(--text-dim);
}

.stat-value {
  font-size: 20px;
  font-weight: 700;
  font-variant-numeric: tabular-nums;
  color: var(--accent);
  overflow: hidden;
  text-overflow: ellipsis;
}

.stat-sub {
  font-size: 11px;
  color: var(--text-dim);
}

.section-title {
  font-size: 13px;
  font-weight: 650;
  color: var(--text-muted);
  margin-top: 4px;
}

/* ── 条形图 ── */
.legend {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 14px;
  list-style: none;
  font-size: 11px;
  color: var(--text-muted);
}

.legend li {
  display: inline-flex;
  align-items: center;
  gap: 5px;
}

.legend-total {
  color: var(--text-dim);
}

.dot {
  width: 9px;
  height: 9px;
  border-radius: 2px;
}

.dot.prompt {
  background: var(--accent);
}

.dot.completion {
  background: var(--ok);
}

.chart {
  display: flex;
  align-items: flex-end;
  gap: 6px;
  height: 160px;
  padding: 10px 12px;
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  background: var(--input-bg);
}

.chart-col {
  flex: 1 1 0;
  min-width: 18px;
  display: flex;
  flex-direction: column;
  justify-content: flex-end;
  gap: 6px;
  height: 100%;
}

.bar-track {
  flex: 1 1 auto;
  display: flex;
  align-items: flex-end;
  /* 12 天以上柱子会变窄，给个下限让窄屏仍可读 */
  min-height: 0;
}

.bar {
  width: 100%;
  display: flex;
  flex-direction: column;
  justify-content: flex-end;
  border-radius: var(--radius-sm) var(--radius-sm) 2px 2px;
  overflow: hidden;
  background: var(--accent-soft);
  transition: height var(--slow);
}

.bar-seg.prompt {
  background: var(--accent);
}

.bar-seg.completion {
  background: var(--ok);
}

.chart-label {
  flex: none;
  text-align: center;
  font-size: 10px;
  color: var(--text-dim);
  white-space: nowrap;
}

/* ── 表格 ── */
.table-scroll {
  overflow-x: auto;
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  background: var(--input-bg);
  overscroll-behavior-x: contain;
}

.data-table {
  width: 100%;
  min-width: 620px;
  border-collapse: collapse;
  font-size: 13px;
}

.data-table th,
.data-table td {
  padding: 9px 12px;
  text-align: left;
  border-bottom: 1px solid var(--border);
}

.data-table thead th {
  position: sticky;
  top: 0;
  z-index: var(--z-sticky);
  background: var(--bg-3);
  font-size: 12px;
  font-weight: 600;
  color: var(--text-muted);
  white-space: nowrap;
}

.data-table tbody tr:last-child td {
  border-bottom: none;
}

.data-table tbody tr:hover td {
  background: var(--hover);
}

.mono {
  font-family: var(--mono);
  color: var(--text-dim);
}

.strong {
  font-weight: 650;
  font-variant-numeric: tabular-nums;
}

/* 排行里用户名后面的「#id」，弱化但不隐藏（排查问题时要看得到） */
.dim {
  font-size: 11px;
  opacity: 0.7;
}

.nowrap {
  white-space: nowrap;
}

.rank-cell {
  width: 140px;
}

.rank-track {
  height: 8px;
  border-radius: var(--radius-pill);
  background: var(--hover);
  overflow: hidden;
}

.rank-bar {
  height: 100%;
  border-radius: var(--radius-pill);
  background: var(--accent);
  transition: width var(--slow);
}

.state {
  padding: 22px 12px;
  text-align: center;
  color: var(--text-dim);
  font-size: 13px;
}

.state.error {
  padding: 10px 12px;
  text-align: left;
  border-radius: var(--radius-md);
  color: var(--danger);
  background: color-mix(in srgb, var(--danger) 10%, transparent);
}

.note {
  font-size: 11px;
  line-height: 1.7;
  color: var(--text-dim);
}

.note code {
  font-family: var(--mono);
  padding: 1px 5px;
  border-radius: var(--radius-sm);
  background: var(--code-bg);
}

@media (max-width: 640px) {
  .chart {
    height: 130px;
    padding: 8px;
    gap: 4px;
  }
}
</style>
