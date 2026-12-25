<script setup>
import { computed, onMounted, ref } from 'vue'
import { wikiApi } from '@/api/wiki'
import { toast } from '@/composables/useToast'

const activeTab = ref('pages') // pages | revisions | reports | gaps
const loading = ref(false)
const keyword = ref('')
const sortBy = ref('ask_count')

const pages = ref([])
const selectedPage = ref(null)
const revisions = ref([])
const gaps = ref([])
const reports = ref([])
const activeReport = ref(null)
const budget = ref(null)
const lintReport = ref(null)
const gapFeedbackMap = ref({})
const revealedQuizIdx = ref({})

const parsedQuizzes = computed(() => {
  if (!activeReport.value?.quizJson) return []
  try {
    const arr = JSON.parse(activeReport.value.quizJson)
    return Array.isArray(arr) ? arr : []
  } catch {
    return []
  }
})

async function refreshAll() {
  loading.value = true
  try {
    const [p, r, g, rep, b] = await Promise.all([
      wikiApi.listPages({ keyword: keyword.value || undefined, sortBy: sortBy.value, limit: 80 }),
      wikiApi.listRevisions({ status: 'ALL', limit: 40 }),
      wikiApi.listGaps({ status: 'OPEN', limit: 50 }),
      wikiApi.listRecentReports(14),
      wikiApi.getBudget(),
    ])
    pages.value = p || []
    revisions.value = r || []
    gaps.value = g || []
    reports.value = rep || []
    activeReport.value = reports.value[0] || null
    budget.value = b || null
    if (!selectedPage.value && pages.value.length > 0) {
      selectedPage.value = pages.value[0]
    }
  } catch (err) {
    toast.error(err.message || '加载 Wiki 数据失败')
  } finally {
    loading.value = false
  }
}

async function loadPages() {
  try {
    pages.value = (await wikiApi.listPages({
      keyword: keyword.value || undefined,
      sortBy: sortBy.value,
      limit: 80,
    })) || []
  } catch (err) {
    toast.error(err.message || '查询 Wiki 失败')
  }
}

async function toggleMastery(page) {
  const next = page.masteryStatus === 'MASTERED' ? 'LEARNING' : 'MASTERED'
  try {
    const updated = await wikiApi.patchPage(page.id, { masteryStatus: next })
    page.masteryStatus = updated.masteryStatus
    if (selectedPage.value?.id === page.id) selectedPage.value = updated
    toast.success(next === 'MASTERED' ? '已标记为已掌握' : '已重新标记为学习中')
  } catch (err) {
    toast.error(err.message || '更新状态失败')
  }
}

async function onRollback(rev) {
  try {
    await wikiApi.rollbackRevision(rev.id)
    toast.success(`修订 #${rev.id} 已一键回滚至历史快照`)
    await refreshAll()
  } catch (err) {
    toast.error(err.message || '回滚失败')
  }
}

async function onApplyRevision(rev) {
  try {
    await wikiApi.applyRevision(rev.id)
    toast.success(`修订 #${rev.id} 已合入 Wiki`)
    await refreshAll()
  } catch (err) {
    toast.error(err.message || '合入失败')
  }
}

async function onTriggerReview() {
  try {
    const task = await wikiApi.triggerReview()
    toast.success(`异步复盘任务已提交（${task?.status || 'PENDING'}），稍后刷新查看最新日报与 Wiki`)
    setTimeout(refreshAll, 2500)
  } catch (err) {
    toast.error(err.message || '触发复盘失败')
  }
}

async function onRunLint() {
  try {
    lintReport.value = await wikiApi.runLint()
    toast.success(`体检完成：${lintReport.value.totalPages} 篇 Wiki，发现 ${lintReport.value.findings?.length || 0} 项建议`)
  } catch (err) {
    toast.error(err.message || '执行体检失败')
  }
}

async function onResolveGap(gap) {
  const fb = (gapFeedbackMap.value[gap.id] || '').trim()
  if (!fb) {
    toast.warning('请先填写补充解答或纠偏结论')
    return
  }
  try {
    await wikiApi.resolveGap(gap.id, { userFeedback: fb })
    gapFeedbackMap.value[gap.id] = ''
    toast.success('已反哺沉淀进自进化 Wiki 并关闭该缺口')
    await refreshAll()
  } catch (err) {
    toast.error(err.message || '补全缺口失败')
  }
}

onMounted(refreshAll)
</script>

<template>
  <section class="wiki-page">
    <header class="wiki-head">
      <div>
        <h1>自进化 Wiki · 顽固盲区与每日复盘</h1>
        <p class="sub">
          浏览器剪藏与划词问答自动合订演进 · 自动生效并留存完整快照（支持一键回滚）
        </p>
      </div>
      <div class="head-actions">
        <span v-if="budget" class="budget-pill">
          后台预算：{{ budget.usedToday }} / {{ budget.dailyBudget }} tokens
        </span>
        <button class="btn accent" type="button" @click="onTriggerReview">⚡ 立即复盘</button>
        <button class="btn" type="button" @click="onRunLint">🩺 一键体检</button>
        <button class="btn" type="button" :disabled="loading" @click="refreshAll">↻ 刷新</button>
      </div>
    </header>

    <nav class="tab-bar">
      <button :class="['tab-btn', { active: activeTab === 'pages' }]" @click="activeTab = 'pages'">
        📚 百科 & 顽固盲区 ({{ pages.length }})
      </button>
      <button :class="['tab-btn', { active: activeTab === 'revisions' }]" @click="activeTab = 'revisions'">
        🕒 修订历史与回滚 ({{ revisions.length }})
      </button>
      <button :class="['tab-btn', { active: activeTab === 'reports' }]" @click="activeTab = 'reports'">
        📅 每日复盘与自测 ({{ reports.length }})
      </button>
      <button :class="['tab-btn', { active: activeTab === 'gaps' }]" @click="activeTab = 'gaps'">
        🩺 知识缺口 & 体检 ({{ gaps.length }})
      </button>
    </nav>

    <!-- Tab 1: 自进化 Wiki & 顽固盲区榜 -->
    <div v-if="activeTab === 'pages'" class="split-grid">
      <div class="list-pane">
        <div class="toolbar">
          <input v-model="keyword" class="search-input" placeholder="搜索主题标题或正文..." @keyup.enter="loadPages" />
          <select v-model="sortBy" class="sort-select" @change="loadPages">
            <option value="ask_count">按盲区频次</option>
            <option value="updated_at">按最近更新</option>
          </select>
        </div>
        <div v-if="!pages.length" class="empty">暂无 Wiki 主题页，上传文档、浏览器剪藏或点击「⚡ 立即复盘」后自动生成。</div>
        <article
          v-for="p in pages"
          :key="p.id"
          :class="['card-item', { selected: selectedPage?.id === p.id }]"
          @click="selectedPage = p"
        >
          <div class="card-top">
            <strong>{{ p.title }}</strong>
            <span class="ask-badge">已问 {{ p.askCount || 1 }} 次</span>
          </div>
          <p class="card-summary">{{ p.summary }}</p>
          <div class="card-meta">
            <span class="domain-chip">{{ p.domain || '通用' }}</span>
            <span>v{{ p.version || 1 }}</span>
            <span :class="['mastery', p.masteryStatus === 'MASTERED' ? 'ok' : '']">
              {{ p.masteryStatus === 'MASTERED' ? '已掌握' : '学习中' }}
            </span>
          </div>
        </article>
      </div>
      <div class="detail-pane">
        <template v-if="selectedPage">
          <div class="detail-head">
            <div>
              <h2>{{ selectedPage.title }}</h2>
              <div class="card-meta">
                <span class="domain-chip">{{ selectedPage.domain }}</span>
                <span>版本 v{{ selectedPage.version }}</span>
                <span>盲区频次 {{ selectedPage.askCount }}</span>
              </div>
            </div>
            <button class="btn" type="button" @click="toggleMastery(selectedPage)">
              {{ selectedPage.masteryStatus === 'MASTERED' ? '标为学习中' : '✓ 标为已掌握' }}
            </button>
          </div>
          <pre class="md-raw">{{ selectedPage.contentMd }}</pre>
        </template>
        <div v-else class="empty">点击左侧主题页查看完整结构化 Wiki 正文</div>
      </div>
    </div>

    <!-- Tab 2: 修订历史与一键回滚 -->
    <div v-else-if="activeTab === 'revisions'" class="stack-pane">
      <div v-if="!revisions.length" class="empty">暂无 AI 自动进化修订记录。</div>
      <article v-for="rev in revisions" :key="rev.id" class="rev-card">
        <div class="card-top">
          <div>
            <strong>#{{ rev.id }} · {{ rev.proposedTitle }}</strong>
            <span class="domain-chip">{{ rev.triggerType }} / {{ rev.action }}</span>
            <span class="status-chip">{{ rev.status }}</span>
          </div>
          <div class="rev-actions">
            <button v-if="rev.status === 'PENDING'" class="btn accent" @click="onApplyRevision(rev)">✓ 确认合入</button>
            <button v-if="rev.status === 'APPLIED'" class="btn danger" @click="onRollback(rev)">↩ 一键回滚</button>
          </div>
        </div>
        <p class="card-summary">{{ rev.diffSummary }}</p>
        <p v-if="rev.conflictNote" class="conflict-box">⚠ 冲突演进提示：{{ rev.conflictNote }}</p>
      </article>
    </div>

    <!-- Tab 3: 每日复盘日报与 3 道交互自测题 -->
    <div v-else-if="activeTab === 'reports'" class="stack-pane">
      <div v-if="!activeReport" class="empty">暂无复盘日报，完成几次划词伴学后点击右上角「⚡ 立即复盘」即可生成。</div>
      <template v-else>
        <div class="report-stats">
          <div class="stat-box"><span>日期</span><strong>{{ activeReport.reportDate }}</strong></div>
          <div class="stat-box"><span>复盘会话</span><strong>{{ activeReport.totalSessions }}</strong></div>
          <div class="stat-box"><span>新建 Wiki</span><strong>{{ activeReport.newWikiCount }}</strong></div>
          <div class="stat-box"><span>命中老盲区</span><strong>{{ activeReport.blindSpotHitCount }}</strong></div>
        </div>
        <pre class="md-raw">{{ activeReport.summaryMd }}</pre>
        <h3 v-if="parsedQuizzes.length">🎯 今日交互自测题（{{ parsedQuizzes.length }} 题）</h3>
        <article v-for="(quiz, idx) in parsedQuizzes" :key="idx" class="rev-card">
          <strong>Q{{ idx + 1 }}. {{ quiz.question }}</strong>
          <ul class="quiz-opts">
            <li v-for="(opt, oi) in quiz.options || []" :key="oi">{{ opt }}</li>
          </ul>
          <button class="btn" type="button" @click="revealedQuizIdx[idx] = !revealedQuizIdx[idx]">
            {{ revealedQuizIdx[idx] ? '隐藏解析' : '查看参考答案与解析' }}
          </button>
          <div v-if="revealedQuizIdx[idx]" class="quiz-answer">
            <div><strong>答案：</strong>{{ quiz.answer }}</div>
            <div><strong>解析：</strong>{{ quiz.explanation }}</div>
          </div>
        </article>
      </template>
    </div>

    <!-- Tab 4: 知识缺口 & 体检结果 -->
    <div v-else class="stack-pane">
      <div v-if="lintReport" class="rev-card">
        <strong>🩺 最新 Wiki 健康体检</strong>
        <p class="card-summary">
          共 {{ lintReport.totalPages }} 篇 · 断链 {{ lintReport.brokenLinkCount }} 处 · 孤立页 {{ lintReport.orphanPageCount }} 篇 · 同名候选 {{ lintReport.duplicateTitleCount }} 组
        </p>
        <ul v-if="lintReport.findings?.length" class="quiz-opts">
          <li v-for="(f, i) in lintReport.findings" :key="i">
            [{{ f.type }}] 《{{ f.pageTitle }}》：{{ f.detail }}
          </li>
        </ul>
      </div>

      <div v-if="!gaps.length" class="empty">当前没有待处理的知识缺口（RAG 零命中或拒答问题会自动沉淀于此）。</div>
      <article v-for="g in gaps" :key="g.id" class="rev-card">
        <div class="card-top">
          <strong>缺口 #{{ g.id }} · {{ g.question }}</strong>
          <span class="domain-chip">{{ g.triggerReason }}</span>
        </div>
        <div class="gap-form">
          <input v-model="gapFeedbackMap[g.id]" class="search-input" placeholder="输入一句核心结论或纠偏，直接反哺生成 Wiki..." />
          <button class="btn accent" type="button" @click="onResolveGap(g)">补充并进化 Wiki</button>
        </div>
      </article>
    </div>
  </section>
</template>

<style scoped>
.wiki-page { height: 100%; overflow-y: auto; padding: 20px 24px; display: flex; flex-direction: column; gap: 16px; }
.wiki-head { display: flex; justify-content: space-between; align-items: flex-start; gap: 12px; flex-wrap: wrap; }
.wiki-head h1 { font-size: 21px; font-weight: 650; letter-spacing: -0.02em; margin: 0 0 4px; color: var(--text); }
.sub { font-size: 13px; color: var(--text-muted); margin: 0; }
.head-actions { display: flex; gap: 8px; align-items: center; flex-wrap: wrap; }
.budget-pill { font-size: 12px; padding: 4px 10px; border-radius: 999px; background: var(--bg-2); border: 1px solid var(--border); color: var(--text-muted); }
.btn { padding: 6px 12px; border-radius: var(--radius-md); border: 1px solid var(--border-2); background: var(--panel-bg); color: var(--text); font-size: 12.5px; cursor: pointer; transition: all var(--fast); }
.btn:hover { background: var(--hover); border-color: var(--border-strong); }
.btn.accent { background: var(--accent); border-color: var(--accent); color: var(--accent-contrast); font-weight: 600; }
.btn.accent:hover { background: var(--accent-hover); border-color: var(--accent-hover); }
.btn.danger { border-color: color-mix(in srgb, var(--danger) 45%, transparent); color: var(--danger); }
.tab-bar { display: flex; gap: 8px; border-bottom: 1px solid var(--border); padding-bottom: 8px; flex-wrap: wrap; }
.tab-btn { padding: 6px 12px; border-radius: var(--radius-md); border: none; background: transparent; color: var(--text-muted); cursor: pointer; font-size: 13px; transition: all var(--fast); }
.tab-btn:hover { background: var(--hover); color: var(--text); }
.tab-btn.active { background: var(--accent-soft); color: var(--accent); font-weight: 600; }
.split-grid { display: grid; grid-template-columns: 340px 1fr; gap: 16px; min-height: 460px; }
.list-pane, .detail-pane, .stack-pane { display: flex; flex-direction: column; gap: 10px; }
.toolbar, .gap-form { display: flex; gap: 8px; }
.search-input { flex: 1; padding: 7px 10px; border: 1px solid var(--border-2); border-radius: var(--radius-md); font-size: 13px; background: var(--input-bg); color: var(--text); }
.sort-select { padding: 7px 8px; border: 1px solid var(--border-2); border-radius: var(--radius-md); font-size: 12.5px; background: var(--input-bg); color: var(--text); }
.card-item, .rev-card { padding: 12px 14px; border: 1px solid var(--border); border-radius: var(--radius-lg); background: var(--panel-bg); display: flex; flex-direction: column; gap: 6px; transition: border-color var(--fast), background var(--fast); }
.card-item { cursor: pointer; }
.card-item:hover { border-color: var(--border-2); }
.card-item.selected { border-color: var(--accent); box-shadow: 0 0 0 1px color-mix(in srgb, var(--accent) 32%, transparent); }
.card-top { display: flex; justify-content: space-between; align-items: center; gap: 8px; flex-wrap: wrap; }
.ask-badge { font-size: 11.5px; padding: 2px 8px; border-radius: 999px; background: var(--accent-soft); color: var(--accent); font-weight: 600; }
.card-summary { font-size: 12.5px; color: var(--text-muted); margin: 0; }
.card-meta { display: flex; gap: 8px; align-items: center; font-size: 11.5px; color: var(--text-dim); }
.domain-chip, .status-chip { padding: 1px 7px; border-radius: 6px; background: var(--bg-2); color: var(--text-muted); font-size: 11.5px; margin-left: 6px; }
.mastery.ok { color: var(--ok); font-weight: 600; }
.detail-pane { padding: 16px; border: 1px solid var(--border); border-radius: var(--radius-lg); background: var(--panel-bg); }
.detail-head { display: flex; justify-content: space-between; align-items: flex-start; gap: 12px; border-bottom: 1px solid var(--border); padding-bottom: 10px; }
.md-raw { white-space: pre-wrap; font-family: inherit; font-size: 13.5px; line-height: 1.7; margin: 0; background: var(--bg-2); padding: 12px; border-radius: var(--radius-md); color: var(--text); }
.conflict-box { margin: 0; padding: 6px 10px; border-radius: 8px; background: color-mix(in srgb, var(--danger) 12%, transparent); color: var(--danger); font-size: 12px; }
.report-stats { display: grid; grid-template-columns: repeat(4, 1fr); gap: 10px; }
.stat-box { padding: 12px; border: 1px solid var(--border); border-radius: var(--radius-lg); background: var(--panel-bg); display: flex; flex-direction: column; gap: 4px; }
.stat-box span { font-size: 12px; color: var(--text-muted); }
.stat-box strong { font-size: 18px; color: var(--text); }
.quiz-opts { margin: 4px 0 8px; padding-left: 18px; font-size: 13px; }
.quiz-answer { margin-top: 8px; padding: 8px 10px; border-radius: 8px; background: color-mix(in srgb, var(--ok) 12%, transparent); color: var(--ok); font-size: 12.5px; }
.empty { padding: 28px; text-align: center; color: var(--text-dim); border: 1px dashed var(--border-2); border-radius: var(--radius-lg); }
@media (max-width: 900px) { .split-grid { grid-template-columns: 1fr; } .report-stats { grid-template-columns: repeat(2, 1fr); } }
</style>
