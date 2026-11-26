import { api } from './http'

/**
 * 模拟面试接口（后端 cn.ray.trigger.http.InterviewController，字段以它为准）
 *
 * 为什么单独建文件：面试的路径/参数与对话、知识库都不同，
 * 集中在一处便于后端改字段时只动一行；这里只做「声明」，不做业务判断。
 *
 * 后端 DTO（toDto）字段：
 *   id, sessionId, documentId, documentTitle, status, reportStatus,
 *   report, createdAt, finishedAt
 *   - status:       IN_PROGRESS | COMPLETED
 *   - reportStatus: NONE | READY | FAILED
 *   - createdAt / finishedAt 是 LocalDateTime.toString()（无时区，如 2025-01-02T10:03:04）
 */
export const interviewApi = {
  /**
   * 发起面试
   * 注意：body 是 StartRequest{userId,sessionId,documentId,documentTitle}，
   * 不是 /api/sessions 那套 {mode,title,scopeTag}，别混用。
   * 已有进行中面试时后端返回 code=409（HTTP 仍 200），需由调用方识别。
   */
  start: ({ userId, sessionId, documentId, documentTitle }) =>
    api.post('/interviews/start', { userId, sessionId: sessionId ?? null, documentId, documentTitle }),

  /** 面试记录列表（后端按 userId 过滤，倒序由后端决定） */
  list: (userId) => api.get('/interviews', { params: { userId } }),

  /** 单条详情（用于报告页直链刷新时拉数据） */
  detail: (id, userId) => api.get(`/interviews/${id}`, { params: { userId } }),

  /**
   * 结束面试并落库报告
   * body 必须是 JSON 对象（后端用 @RequestBody Map 接收），report 为空串时后端会把
   * reportStatus 置为 FAILED，所以生成失败也要照常调它，避免面试卡在 IN_PROGRESS。
   */
  complete: (id, userId, report = '') =>
    api.post(`/interviews/${id}/complete`, { report: report ?? '' }, { params: { userId } }),

  /** 重新生成 / 覆写报告（F-45），同样只以 report 文本为准 */
  updateReport: (id, userId, report = '') =>
    api.post(`/interviews/${id}/report`, { report: report ?? '' }, { params: { userId } }),

  /** 删除面试记录 */
  remove: (id, userId) => api.delete(`/interviews/${id}`, { params: { userId } }),
}

/** 面试状态 → 中文文案（列表、报告页、横幅共用，避免各处硬编码） */
export const INTERVIEW_STATUS_TEXT = {
  IN_PROGRESS: '进行中',
  COMPLETED: '已完成',
  FAILED: '失败',
}

/** 报告状态 → 中文文案 */
export const REPORT_STATUS_TEXT = {
  NONE: '未生成',
  READY: '报告就绪',
  FAILED: '生成失败，可重新生成',
}

/** 状态徽标的语义色（对应 tokens 里的 --warn/--ok/--danger） */
export function statusTone(status) {
  if (status === 'IN_PROGRESS') return 'warn'
  if (status === 'COMPLETED') return 'ok'
  if (status === 'FAILED') return 'bad'
  return 'muted'
}

export function reportTone(reportStatus) {
  if (reportStatus === 'READY') return 'ok'
  if (reportStatus === 'FAILED') return 'bad'
  return 'muted'
}

/**
 * 报告提示词
 *
 * 为什么把「评分维度」写进 Markdown 标题：后端 interview 表没有分数字段
 * （InterviewEntity 只有 report 文本），所以维度只能在正文里约定，
 * 前端再按标题解析成卡片，见 components/interview/interviewFormat.js。
 */
export const REPORT_DIMENSIONS = ['亮点', '不足', '改进建议']

/**
 * 面试官开场的固定提示词
 *
 * ⚠️ 素材不再由这里提供：并入 KB 模式后，面试会话的作用域锁定为单篇文档
 * （scope_tag = document:{id}），服务端直接读该文档全文注入 system prompt，
 * 面试官人设也在服务端（InterviewPrompts）。前端只需触发开场。
 */
export function buildKickoffPrompt() {
  return '请开始面试。'
}

/** 结束面试时让模型产出的报告格式（与 REPORT_DIMENSIONS 对应） */
export function buildReportPrompt() {
  return (
    '本次面试到此结束。请只根据以上对话内容生成面试总结报告（Markdown），必须包含：\n' +
    REPORT_DIMENSIONS.map((d) => `## ${d}`).join('\n') +
    '\n直接输出报告正文，不要开场白，不要调用工具。'
  )
}

/** 重新生成报告：历史对话以纯文本塞进提示词（旧版 regenerateReport 的做法） */
export function buildRegeneratePrompt(historyText) {
  return (
    '请根据以下面试对话生成总结报告（Markdown），必须包含：\n' +
    REPORT_DIMENSIONS.map((d) => `## ${d}`).join('\n') +
    '\n直接输出报告正文。\n\n【面试对话】\n' +
    (historyText || '（无对话记录，请给出通用面试报告模板）')
  )
}

/**
 * 把面试共用的聊天会话还原成用户能看懂的对话：
 * 后端保存的是 Agent prompt（例如「【我的回答】...」），这里去掉编排外壳，
 * 同时隐藏开场指令和报告生成指令，避免历史页显示内部提示词。
 */
export function normalizeInterviewHistory(messages) {
  const result = []
  let afterReportPrompt = false
  for (const raw of Array.isArray(messages) ? messages : []) {
    const role = String(raw?.role || '').toLowerCase()
    const content = String(raw?.content ?? raw?.text ?? '')
    if (role === 'user') {
      if (content.startsWith('【面试素材】') || content.trim() === '请开始面试。') continue
      if (content.startsWith('本次面试到此结束') || content.startsWith('请根据以下面试对话生成总结报告')) {
        afterReportPrompt = true
        continue
      }
      const answerMatch = content.match(/^【我的回答】([\s\S]*?)(?:\n\n|$)/)
      const cleaned = (answerMatch ? answerMatch[1] : content).trim()
      result.push({
        id: raw?.id || `history-${result.length}`,
        role: 'user',
        text: cleaned,
        content: cleaned,
        state: 'done',
        status: raw?.status,
        citations: raw?.citations,
        attachments: raw?.attachments,
        createdAt: raw?.createdAt,
        system: false,
      })
      continue
    }
    if (role === 'assistant' && !afterReportPrompt) {
      result.push({
        id: raw?.id || `history-${result.length}`,
        role: 'assistant',
        text: content,
        content,
        state: 'done',
        status: raw?.status,
        citations: raw?.citations,
        attachments: raw?.attachments,
        createdAt: raw?.createdAt,
        system: false,
      })
    }
  }
  return result
}
