import { defineStore } from 'pinia'

import { streamChat } from '@/api/chat'
import { api, ApiError } from '@/api/http'
import {
  buildRegeneratePrompt,
  buildReportPrompt,
  interviewApi,
} from '@/api/interview'
import { toast } from '@/composables/useToast'
import { useAuthStore } from '@/stores/auth'
import { useSessionStore } from '@/stores/session'

/** 报告生成兜底超时：模型卡住也必须把面试置为已完成，否则用户被 409 锁死（沿用旧版 50s） */
const REPORT_TIMEOUT_MS = 50000

/** 报告流超时后返回的哨兵值，用于区分「模型真的没输出」与「等超时了」 */
const TIMEOUT = Symbol('report-timeout')

function nowId() {
  return Date.now() + Math.floor(Math.random() * 1000)
}

/**
 * 模拟面试 store
 *
 * 为什么把 SSE 编排放 store 而不是视图：答题是「多轮 + 可中断 + 需要跨路由保留」的状态，
 * 视图只负责展示与触发；同时报告生成要在同一处拿到完整对话文本，放视图里会四处透传。
 */
export const useInterviewStore = defineStore('interview', {
  state: () => ({
    /** 当前进行中/最近一次面试（对应后端 DTO） */
    current: null,
    /** 进行中面试的对话气泡：{ id, role, text, state } */
    messages: [],
    /** 答题区正在等模型输出（用于禁用发送、显示思考态） */
    thinking: false,
    /** 正在流式渲染（用于「停止」按钮与 aria-busy） */
    streaming: false,
    /** 结束面试 → 生成报告中 */
    completing: false,
    /** 重新生成报告 / 单独写报告 */
    regenerating: false,
    /** 面试记录列表 */
    records: [],
    recordsLoading: false,
    recordsError: '',
    /** 正在读取的记录详情（报告页用） */
    detail: null,
    detailLoading: false,
    detailError: '',
    /** 发起面试流程状态 */
    starting: false,
  }),

  getters: {
    inProgress: (state) => state.current?.status === 'IN_PROGRESS',
    currentTitle: (state) => state.current?.documentTitle || '未命名素材',
    /** 已答题目数：用于横幅进度提示 */
    answeredCount: (state) => state.messages.filter((m) => m.role === 'user' && !m.system).length,
  },

  actions: {
    /** 当前用户 ID：所有面试接口都按它过滤，令牌拦截器只认这个值 */
    _userId() {
      return useAuthStore().user?.userId ?? 1
    },

    /**
     * 发起面试
     * @returns {Promise<{ ok: boolean, conflict?: boolean }>}
     *   conflict=true 表示后端 409（已有进行中面试），由视图引导「继续上次面试」
     */
    async start({ documentId, documentTitle }) {
      this.starting = true
      try {
        const data = await interviewApi.start({
          userId: this._userId(),
          documentId,
          documentTitle,
        })
        this._beginSession(data)
        // 面试会话由后端创建：立即同步侧边栏，带上服务端标题与 applicationType，
        // 否则会被首轮隐藏的开场提示占位，面试横幅/作用域锁定也认不出这是面试会话
        useSessionStore().refresh().catch(() => {})
        return { ok: true }
      } catch (error) {
        // 业务失败码在 error.code 上（http.js 已拆信封），409 单独放行给视图处理
        if (error instanceof ApiError && (error.code === 409 || error.code === '409')) {
          return { ok: false, conflict: true, message: error.message }
        }
        toast.error(error.message || '发起面试失败')
        return { ok: false, message: error.message }
      } finally {
        this.starting = false
      }
    },

    /**
     * 按会话 ID 找回当前面试
     *
     * 并入 KB 模式后，面试对话发生在 /kb/:sessionId 聊天页 —— 直接打开链接或刷新页面时
     * store 里的 current 是空的，而「结束并生成报告」需要 current.id 才能调 complete。
     * 这里从面试记录里按 sessionId 反查；记录还没加载过就顺带拉一次。
     */
    async restoreBySessionId(sessionId) {
      if (sessionId == null) return null
      const pick = () =>
        this.records.find((item) => String(item.sessionId) === String(sessionId)) || null
      let found = pick()
      if (!found) {
        await this.loadRecords()
        found = pick()
      }
      if (found) this.current = found
      return found
    },

    _beginSession(interview) {
      this.stopStream()
      this.current = interview
      this.messages = []
      this.thinking = false
      this.streaming = false
    },

    /** 清空当前面试态（结束后或离开时按需调用） */
    clearCurrent() {
      this.stopStream()
      this.current = null
      this.messages = []
      this.thinking = false
      this.streaming = false
    },

    /**
     * 拉取面试记录并找出「进行中的面试」用于恢复现场
     * 列表接口已含全部字段，不需要再打 detail，省一次往返。
     * 这里只返回不接管 current：是否恢复由视图决定（避免刷新页面就自动开跑 SSE）。
     */
    async restoreInProgress() {
      this.recordsLoading = true
      this.recordsError = ''
      try {
        const list = await interviewApi.list(this._userId())
        this.records = Array.isArray(list) ? list : []
        return this.records.find((item) => item.status === 'IN_PROGRESS') || null
      } catch (error) {
        this.recordsError = error.message || '面试记录加载失败'
        return null
      } finally {
        this.recordsLoading = false
      }
    },

    async loadRecords() {
      this.recordsLoading = true
      this.recordsError = ''
      try {
        const list = await interviewApi.list(this._userId())
        this.records = Array.isArray(list) ? list : []
      } catch (error) {
        this.recordsError = error.message || '面试记录加载失败'
        toast.error(this.recordsError)
      } finally {
        this.recordsLoading = false
      }
    },

    async loadDetail(id) {
      this.detailLoading = true
      this.detailError = ''
      try {
        this.detail = await interviewApi.detail(id, this._userId())
        return this.detail
      } catch (error) {
        this.detailError = error.message || '报告加载失败'
        return null
      } finally {
        this.detailLoading = false
      }
    },

    async removeRecord(id) {
      try {
        await interviewApi.remove(id, this._userId())
        this.records = this.records.filter((item) => String(item.id) !== String(id))
        if (this.current && String(this.current.id) === String(id)) {
          this.clearCurrent()
        }
        if (this.detail && String(this.detail.id) === String(id)) {
          this.detail = null
        }
        toast.success('面试记录已删除')
        return true
      } catch (error) {
        toast.error(error.message || '面试记录删除失败')
        return false
      }
    },

    /**
     * 统一的流式调用：把 SSE 增量写进指定气泡
     * @param {string} prompt
     * @param {object} [options]
     * @param {number|null} [options.sessionId] 默认用当前面试的会话；报告页重生成要显式传
     * @returns {Promise<{ aborted: boolean, text: string, error: string }>}
     */
    async _stream(prompt, { kind = 'text', sessionId: explicitSession } = {}) {
      const sessionId = explicitSession ?? this.current?.sessionId ?? null
      const userId = this._userId()
      const bubble = { id: nowId(), role: 'assistant', text: '', state: 'streaming', system: false }
      let created = false

      const controller = new AbortController()
      this._abort = controller
      this.streaming = true
      let errorText = ''

      try {
        await streamChat({
          message: prompt,
          // 面试已并入 KB 模式：会话是 kb 会话（作用域=单篇文档），服务端按
          // applicationType=interview 走面试人设。不再是独立的 'interview' 模式。
          mode: 'kb',
          sessionId,
          userId,
          signal: controller.signal,
          onEvent: (event) => {
            if (event.type === 'session' && event.sessionId && this.current) {
              // 首条流会回传新会话 ID，写回当前面试，后续轮次才在同一会话里继续
              this.current.sessionId = event.sessionId
            }
            if (event.type === 'delta') {
              if (!created) {
                // 只有真的收到增量才挂气泡，避免失败时留一条空气泡
                this.messages.push(bubble)
                created = true
              }
              bubble.text += event.content
            }
            if (event.type === 'error') {
              errorText = event.message || '生成失败'
            }
          },
        })
      } catch (error) {
        if (error?.name === 'AbortError') {
          if (created) bubble.state = 'cancelled'
          return { aborted: true, text: bubble.text, error: '' }
        }
        errorText = error?.message || '网络异常，生成中断'
      } finally {
        this.streaming = false
        // 不能用 stopStream 之外的路径清空 _abort：它是「当前是否有流在跑」的唯一真相，
        // 只在这里置空才能保证 stopStream/超时断流拿到的永远是活跃的那个 controller。
        if (this._abort === controller) this._abort = null
      }

      if (created) {
        if (errorText) {
          bubble.state = 'error'
        } else {
          bubble.state = 'done'
          bubble.text = stripDoneMarker(bubble.text)
        }
      } else if (errorText) {
        // 一个增量都没有：直接给出可见错误，别让用户对着空气等
        bubble.text = errorText
        bubble.state = 'error'
        this.messages.push(bubble)
      }

      // 为什么不直接 return bubble.text：调用方（报告/重生成）需要同时知道是否出错，
      // 才能决定要不要继续调 complete/updateReport 把状态落地。
      return { aborted: false, text: bubble.text, error: errorText }
    },

    /** 用户点「停止」：中断 fetch，后端会把半截回答以 CANCELLED 落库 */
    stopStream() {
      if (this._abort) {
        this._abort.abort()
        this._abort = null
      }
      this.streaming = false
      this.thinking = false
    },

    /**
     * 超时兜底：Promise.race 先返回时流还挂在网络上，必须主动断开，
     * 否则同一会话会被后续的报告请求并发写入。
     */
    _abortLingeringStream() {
      if (this._abort) {
        this._abort.abort()
        this._abort = null
      }
    },

    /**
     * 结束面试并生成报告
     *
     * 流程对齐旧版：让模型写报告 → POST complete 落库 → 返回落库后的 DTO 供跳转。
     * 报告生成失败/超时也要调 complete（空报告），否则面试永远停在 IN_PROGRESS，
     * 用户之后每次发起都会被 409 挡住。
     * @returns {Promise<{ ok: boolean, data?: object, reportText?: string, error?: string }>}
     */
    async finishAndReport() {
      if (!this.current) return { ok: false, error: '没有进行中的面试' }
      this.stopStream()
      this.completing = true
      let reportText = ''
      try {
        const result = await Promise.race([
          this._stream(buildReportPrompt(), { kind: 'report' }),
          new Promise((resolve) => {
            setTimeout(() => resolve({ aborted: false, text: TIMEOUT, error: '' }), REPORT_TIMEOUT_MS)
          }),
        ])
        if (result.text === TIMEOUT) {
          // 先断流：否则下面的 complete 会和仍在写会话的报告流并发
          this._abortLingeringStream()
        } else {
          reportText = (result.text || '').trim()
          // 流内报错（如 {"error":...}）也要落库，只是报告为空、状态置 FAILED
          if (result.error) console.warn('[interview] 报告生成降级：', result.error)
        }
      } catch (error) {
        console.warn('[interview] 报告生成异常：', error?.message)
      }

      const id = this.current.id
      try {
        const data = await interviewApi.complete(id, this._userId(), reportText)
        this.current = data
        return { ok: true, data, reportText }
      } catch (error) {
        return {
          ok: false,
          error: error.message || '报告保存失败',
          // 落库失败时把已生成的文本交给视图，避免用户白等（旧版同样兜底）
          reportText,
          data: { ...this.current, report: reportText, status: 'COMPLETED', reportStatus: reportText ? 'READY' : 'FAILED' },
        }
      } finally {
        this.completing = false
      }
    },

    /**
     * 重新生成报告（F-45）
     * 先拉会话历史 → 模型重写 → POST /report 覆写。
     * 历史消息接口在 SessionController（其他模块负责），这里用只读 GET，缺失时降级成通用模板。
     */
    async regenerateReport(interview) {
      const target = interview || this.detail || this.current
      if (!target?.id) return { ok: false, error: '没有可重新生成的面试' }
      this.regenerating = true
      const id = target.id
      try {
        const detail = target.sessionId != null ? target : await interviewApi.detail(id, this._userId())
        let historyText = ''
        if (detail?.sessionId) {
          try {
            const messages = await fetchSessionMessages(detail.sessionId, this._userId())
            historyText = (messages || [])
              .map((m) => `${m.role || 'unknown'}: ${m.content ?? ''}`)
              .join('\n')
          } catch {
            // 历史拉不到不影响重写：用通用模板兜底，总比什么都不给好
            historyText = ''
          }
        }
        // 显式传 sessionId：报告页重生成时 this.current 可能指向别的面试（或为空），
        // 用当前面试的会话会把报告写进错误的对话。
        const { text } = await this._stream(buildRegeneratePrompt(historyText), {
          kind: 'report',
          sessionId: detail?.sessionId ?? null,
        })
        const reportText = (text || '').trim()
        const data = await interviewApi.updateReport(id, this._userId(), reportText)
        this.detail = data
        if (this.current?.id === id) this.current = data
        return { ok: true, data }
      } catch (error) {
        return { ok: false, error: error.message || '重新生成失败' }
      } finally {
        this.regenerating = false
      }
    },
  },
})

/** 会话历史拉取：走统一的 api 客户端，才能自动带 X-User-Token 与 401 处理 */
function fetchSessionMessages(sessionId, userId) {
  return api.get(`/sessions/${sessionId}/messages`, { params: { userId } })
}

/** 后端少数路径会带 [DONE] 标记，落库前清掉（沿用旧版 stripDoneMarker 的意图） */
function stripDoneMarker(text) {
  return (text || '').replace(/\[DONE\]/g, '').trimEnd()
}
