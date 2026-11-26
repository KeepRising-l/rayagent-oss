<script setup>
import { computed, ref } from 'vue'

import InterviewBadge from '@/components/interview/InterviewBadge.vue'
import MarkdownBody from '@/components/chat/MarkdownBody.vue'
import RayButton from '@/components/ui/RayButton.vue'
import RayIcon from '@/components/ui/RayIcon.vue'
import { INTERVIEW_STATUS_TEXT, REPORT_STATUS_TEXT, reportTone, statusTone } from '@/api/interview'
import { formatTime, renderMarkdown, splitReportSections } from '@/components/interview/interviewFormat'
import { toast } from '@/composables/useToast'

/**
 * 报告正文 + 评分维度
 *
 * 维度从 Markdown 标题解析而来（见 interviewFormat.splitReportSections）：
 * 后端 interview 表没有分数字段，评分只能在正文里以固定 ## 标题约定，
 * 这里把每段的篇幅做成条形，给出可比对的「权重感」，而不是编造分数。
 */
const props = defineProps({
  interview: { type: Object, default: null },
  loading: { type: Boolean, default: false },
  error: { type: String, default: '' },
  regenerating: { type: Boolean, default: false },
  deleting: { type: Boolean, default: false },
  conversation: { type: Array, default: () => [] },
  conversationLoading: { type: Boolean, default: false },
  conversationError: { type: String, default: '' },
})

const emit = defineEmits(['back', 'regenerate', 'delete', 'refresh', 'refresh-conversation'])

const copied = ref(false)

const report = computed(() => props.interview?.report || '')
const sections = computed(() => splitReportSections(report.value))
const maxWords = computed(() => Math.max(1, ...sections.value.map((s) => s.words)))

const canRegenerate = computed(() => Boolean(props.interview?.id))

function exportMarkdown() {
  if (!report.value) return
  const docTitle = (props.interview?.documentTitle || '模拟面试').replace(/[\\/:*?"<>|]/g, '_')
  const fileName = `面试报告-${docTitle}-#${props.interview?.id || 1}.md`
  const blob = new Blob([report.value], { type: 'text/markdown;charset=utf-8' })
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = fileName
  document.body.appendChild(a)
  a.click()
  a.remove()
  URL.revokeObjectURL(url)
  toast.success('报告 Markdown 已开始下载')
}

function printReport() {
  if (typeof window !== 'undefined' && typeof window.print === 'function') {
    window.print()
  }
}

/** 按标题关键词给维度上色，让「亮点/不足/建议」一眼可分 */
function sectionTone(title) {
  if (/亮点|优势|加分/.test(title)) return 'ok'
  if (/不足|问题|风险|扣分/.test(title)) return 'bad'
  if (/建议|改进|提升/.test(title)) return 'warn'
  return 'accent'
}

async function copyReport() {
  if (!report.value) return
  try {
    await navigator.clipboard.writeText(report.value)
    copied.value = true
    toast.success('报告已复制到剪贴板')
    setTimeout(() => (copied.value = false), 2000)
  } catch {
    // 非 HTTPS / 无权限时剪贴板不可用，用落选方案兜底（旧版没有这个能力）
    try {
      const area = document.createElement('textarea')
      area.value = report.value
      area.style.position = 'fixed'
      area.style.opacity = '0'
      document.body.appendChild(area)
      area.select()
      document.execCommand('copy')
      document.body.removeChild(area)
      toast.success('报告已复制到剪贴板')
    } catch {
      toast.error('复制失败，请手动选择正文复制')
    }
  }
}
</script>

<template>
  <div class="report-wrap">
    <p v-if="loading" class="state" role="status">报告加载中…</p>

    <div v-else-if="error" class="state error" role="alert">
      <span>{{ error }}</span>
      <RayButton size="sm" @click="emit('refresh')">重试</RayButton>
      <RayButton size="sm" variant="ghost" @click="emit('back')">返回面试</RayButton>
    </div>

    <template v-else-if="interview">
      <article class="report-card glass">
        <header class="head">
          <div class="head-main">
            <h2 class="title">
              面试报告 <span class="id">#{{ interview.id }}</span>
            </h2>
            <p class="subtitle">素材文档：{{ interview.documentTitle || '—' }}</p>
          </div>
          <div class="badges">
            <InterviewBadge :tone="statusTone(interview.status)">
              {{ INTERVIEW_STATUS_TEXT[interview.status] || interview.status }}
            </InterviewBadge>
            <InterviewBadge :tone="reportTone(interview.reportStatus)">
              {{ REPORT_STATUS_TEXT[interview.reportStatus] || interview.reportStatus || '未生成' }}
            </InterviewBadge>
          </div>
        </header>

        <dl class="meta">
          <div><dt>开始</dt><dd>{{ formatTime(interview.createdAt) }}</dd></div>
          <div><dt>结束</dt><dd>{{ formatTime(interview.finishedAt) }}</dd></div>
          <div><dt>会话</dt><dd>{{ interview.sessionId ?? '—' }}</dd></div>
          <div><dt>素材 ID</dt><dd>{{ interview.documentId ?? '—' }}</dd></div>
        </dl>

        <div class="actions">
          <RayButton size="sm" variant="ghost" @click="emit('back')">
            <span class="btn-inline"><RayIcon name="arrow-left" :size="14" /> 返回面试</span>
          </RayButton>
          <RayButton size="sm" :disabled="!report" @click="copyReport">
            <span class="btn-inline">
              <RayIcon v-if="copied" name="check" :size="14" />
              {{ copied ? '已复制' : '复制报告' }}
            </span>
          </RayButton>
          <RayButton size="sm" variant="ghost" :disabled="!report" @click="exportMarkdown">
            <span class="btn-inline">
              <RayIcon name="download" :size="14" />
              导出 .md
            </span>
          </RayButton>
          <RayButton size="sm" variant="ghost" :disabled="!report" @click="printReport">
            <span class="btn-inline">
              <RayIcon name="file-text" :size="14" />
              打印 / PDF
            </span>
          </RayButton>
          <RayButton
            v-if="canRegenerate"
            size="sm"
            variant="primary"
            :loading="regenerating"
            :disabled="deleting"
            @click="emit('regenerate')"
          >
            {{ regenerating ? '重新生成中…' : '重新生成报告' }}
          </RayButton>
          <RayButton
            v-if="canRegenerate"
            size="sm"
            variant="danger"
            :loading="deleting"
            :disabled="regenerating"
            @click="emit('delete')"
          >
            <span class="btn-inline">
              <RayIcon name="trash" :size="14" />
              {{ deleting ? '删除中…' : '删除记录' }}
            </span>
          </RayButton>
        </div>
      </article>

      <section v-if="sections.length" class="dimensions" aria-labelledby="dimensions-title">
        <h3 id="dimensions-title" class="dim-title">评分维度</h3>
        <div class="dim-grid">
          <div v-for="section in sections" :key="section.title" class="dim-card">
            <div class="dim-head">
              <span class="dim-name">{{ section.title }}</span>
              <span class="dim-words">{{ section.words }} 字</span>
            </div>
            <div class="bar" role="img" :aria-label="`${section.title}：${section.words} 字`">
              <span
                class="bar-fill"
                :class="sectionTone(section.title)"
                :style="{ width: `${Math.max(8, Math.round((section.words / maxWords) * 100))}%` }"
              ></span>
            </div>
            <p class="dim-body">{{ section.body || '（该维度暂无内容）' }}</p>
          </div>
        </div>
      </section>

      <article class="report-body glass">
        <h3 class="dim-title">报告正文</h3>
        <div v-if="report" class="prose" v-html="renderMarkdown(report)"></div>
        <p v-else class="state">
          该场面试还没有报告内容。可点「重新生成报告」，系统会基于会话历史重新总结。
        </p>
      </article>

      <article class="conversation-card glass" aria-labelledby="conversation-title">
        <header class="conversation-head">
          <h3 id="conversation-title" class="dim-title">面试对话记录</h3>
          <RayButton
            v-if="conversationError"
            size="sm"
            variant="ghost"
            :loading="conversationLoading"
            @click="emit('refresh-conversation')"
          >
            重试
          </RayButton>
        </header>
        <p v-if="conversationLoading" class="state">对话加载中…</p>
        <p v-else-if="conversationError" class="state error">{{ conversationError }}</p>
        <p v-else-if="!conversation.length" class="state">
          这场面试没有关联可回放的对话记录。
        </p>
        <div v-else class="conversation-list">
          <article v-for="message in conversation" :key="message.id" class="conversation-row" :class="message.role">
            <span class="conversation-role">{{ message.role === 'user' ? '我' : '面试官' }}</span>
            <MarkdownBody v-if="message.role === 'assistant'" :content="message.text" />
            <p v-else class="conversation-text">{{ message.text }}</p>
          </article>
        </div>
      </article>
    </template>

    <p v-else class="state">没有找到这场面试，可能已被删除。</p>
  </div>
</template>

<style scoped>
.report-wrap {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  display: grid;
  gap: var(--space-4);
  align-content: start;
  padding: var(--space-5) var(--space-5) var(--space-8);
  max-width: 860px;
  width: 100%;
  margin: 0 auto;
}

.state {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 10px;
  padding: 24px 0;
  font-size: 13px;
  color: var(--text-dim);
}

.state.error {
  color: var(--danger);
}

.report-card,
.report-body {
  padding: var(--space-5);
  border-radius: var(--radius-lg);
  border: 1px solid var(--border-2);
  box-shadow: var(--shadow-lv1);
  display: grid;
  gap: var(--space-3);
}

.head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.title {
  font-size: 18px;
  font-weight: 700;
}

.id {
  color: var(--text-dim);
  font-size: 13px;
  font-weight: 500;
}

.subtitle {
  margin-top: 6px;
  font-size: 12px;
  color: var(--text-muted);
}

.badges {
  display: inline-flex;
  gap: 6px;
}

.meta {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(150px, 1fr));
  gap: 8px;
  padding: 12px;
  border-radius: var(--radius-md);
  background: var(--hover);
}

.meta div {
  display: grid;
  gap: 2px;
}

.meta dt {
  font-size: 11px;
  color: var(--text-dim);
}

.meta dd {
  font-size: 12px;
  color: var(--text);
  font-family: var(--mono);
}

.actions {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
  align-items: center;
}

/* RayIcon 自身是 block 元素，按钮 slot 里用 inline-flex + gap 保证图标与文字同行 */
.btn-inline {
  display: inline-flex;
  align-items: center;
  gap: 5px;
}

/* 路由链接伪装成次级按钮，和 RayButton 的 md/sm 视觉保持同一行基线 */
.link-btn {
  display: inline-flex;
  align-items: center;
  height: 30px;
  padding: 0 10px;
  border-radius: var(--radius-md);
  border: 1px solid var(--border-2);
  background: var(--input-bg);
  color: var(--text);
  font-size: 12px;
  transition: background var(--fast), border-color var(--fast);
}

.link-btn:hover {
  background: var(--hover);
  border-color: var(--border-strong);
}

.dimensions {
  display: grid;
  gap: var(--space-3);
}

.dim-title {
  font-size: 14px;
  font-weight: 650;
}

.dim-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(220px, 1fr));
  gap: var(--space-3);
}

.dim-card {
  padding: var(--space-3) var(--space-4);
  border-radius: var(--radius-md);
  border: 1px solid var(--border-2);
  background: var(--bg-3);
  display: grid;
  gap: 8px;
}

.dim-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 8px;
}

.dim-name {
  font-size: 13px;
  font-weight: 650;
}

.dim-words {
  font-size: 11px;
  color: var(--text-dim);
}

.bar {
  height: 6px;
  border-radius: var(--radius-pill);
  background: var(--hover);
  overflow: hidden;
}

.bar-fill {
  display: block;
  height: 100%;
  border-radius: var(--radius-pill);
  background: var(--accent);
  transition: width var(--slow);
}

.bar-fill.ok { background: var(--ok); }
.bar-fill.warn { background: var(--warn); }
.bar-fill.bad { background: var(--danger); }

.dim-body {
  font-size: 12px;
  line-height: 1.7;
  color: var(--text-muted);
  max-height: 120px;
  overflow: hidden;
  white-space: pre-wrap;
}

.prose {
  font-size: 13px;
  line-height: 1.85;
  color: var(--text);
}

.prose :deep(h2),
.prose :deep(h3) {
  margin: var(--space-4) 0 var(--space-2);
  font-size: 14px;
  font-weight: 700;
}

.prose :deep(h2:first-child),
.prose :deep(h3:first-child) {
  margin-top: 0;
}

.prose :deep(p) {
  margin: 0 0 8px;
}

.prose :deep(ul),
.prose :deep(ol) {
  margin: 4px 0 10px;
  padding-left: 22px;
  display: grid;
  gap: 3px;
}

.prose :deep(blockquote) {
  margin: 8px 0;
  padding-left: 12px;
  border-left: 2px solid var(--border-strong);
  color: var(--text-muted);
}

.prose :deep(code) {
  padding: 1px 5px;
  border-radius: var(--radius-sm);
  background: var(--code-bg);
  font-family: var(--mono);
  font-size: 12px;
}

.prose :deep(.md-code) {
  margin: 10px 0;
  padding: 12px;
  border-radius: var(--radius-sm);
  background: var(--code-bg);
  overflow-x: auto;
}

.conversation-card {
  padding: var(--space-5);
  border-radius: var(--radius-lg);
  border: 1px solid var(--border-2);
  box-shadow: var(--shadow-lv1);
  display: grid;
  gap: var(--space-3);
}

.conversation-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}

.conversation-list {
  display: grid;
  gap: 10px;
}

.conversation-row {
  display: grid;
  grid-template-columns: 52px minmax(0, 1fr);
  gap: 10px;
  padding: 10px 12px;
  border-radius: var(--radius-md);
  background: var(--bg-3);
  border: 1px solid var(--border);
}

.conversation-role {
  color: var(--text-dim);
  font-size: 12px;
  font-weight: 650;
}

.conversation-text {
  margin: 0;
  white-space: pre-wrap;
  line-height: 1.75;
  font-size: 13px;
}

.conversation-row :deep(.md-body) {
  min-width: 0;
}

.conversation-row :deep(.md-body > :first-child) {
  margin-top: 0;
}

@media (max-width: 640px) {
  .report-wrap {
    padding: var(--space-3) 12px var(--space-6);
  }

  .report-card,
  .report-body,
  .conversation-card {
    padding: var(--space-4);
  }

  .conversation-row {
    grid-template-columns: 1fr;
    gap: 4px;
  }
}

@media print {
  .actions,
  .conversation-head button {
    display: none !important;
  }
  .report-wrap {
    max-width: 100%;
    padding: 0;
    overflow: visible;
  }
  .report-card,
  .report-body,
  .conversation-card {
    box-shadow: none;
    break-inside: avoid;
  }
}
</style>
