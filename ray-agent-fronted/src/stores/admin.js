import { defineStore } from 'pinia'

import { adminApi } from '@/api/admin'
import { toast } from '@/composables/useToast'

/** 按自然日统计，1 表示今天（从零点开始），其余窗口均包含今天。 */
export const USAGE_DAY_OPTIONS = [1, 7, 14, 30]

const EMPTY_ANNOUNCEMENT = () => ({ id: null, title: '', content: '', status: 'PUBLISHED' })

/**
 * 管理端 store
 *
 * 各 tab 的数据各自独立加载（谁打开加载谁），并各自持有 loading / error，
 * 避免其中一个接口异常就把整页拖进错误态。
 */
export const useAdminStore = defineStore('admin', {
  state: () => ({
    // ── 用户管理 ──
    users: [],
    usersTotal: 0,
    usersPage: 1,
    usersSize: 10,
    usersKeyword: '',
    usersStatus: '',
    usersLoading: false,
    usersError: '',
    statusBusy: false,
    userActionBusy: false,

    // ── 工具与服务配置中心 ──
    configServices: null,
    configTools: [],
    ingestionSummary: null,
    configLoading: false,
    configError: '',
    savingService: '',
    testingService: '',
    serviceTestResult: {},
    llmModels: [],
    loadingLlmModels: false,
    togglingTool: '',
    retryingKb: false,

    // ── 公告管理 ──
    announcements: [],
    announcementsLoading: false,
    announcementsError: '',
    announcementDraft: EMPTY_ANNOUNCEMENT(),
    savingAnnouncement: false,
    deletingAnnouncement: false,

    // ── 用户反馈管理 ──
    feedbacks: [],
    feedbacksTotal: 0,
    feedbacksPage: 1,
    feedbacksSize: 10,
    feedbacksType: '',
    feedbacksStatus: '',
    feedbacksLoading: false,
    feedbacksError: '',
    feedbackStatusBusy: false,

    // ── 用量看板 ──
    usageDays: 7,
    usageSummary: null,
    usageDaily: [],
    usageByUser: [],
    usageLoading: false,
    usageError: '',

    /**
     * 权限不足标记：路由守卫已把非 ADMIN 挡在外面，但令牌过期 / 角色降级后
     * 用户可能停在页面上，此时第一个请求就会 403——用内联提示代替"空白表格"。
     */
    forbidden: false,

    /** 竞态计数器（显式初始化，避免从 undefined 自增得到 NaN） */
    _usersRequest: 0,
    _configRequest: 0,
    _announcementsRequest: 0,
    _feedbacksRequest: 0,
    _usageRequest: 0,
  }),

  getters: {
    usersTotalPages: (state) => Math.max(1, Math.ceil(state.usersTotal / state.usersSize)),
    feedbacksTotalPages: (state) => Math.max(1, Math.ceil(state.feedbacksTotal / state.feedbacksSize)),
  },

  actions: {
    /** 401 不在这里提示：http 层已统一清登录态并跳登录页 */
    handleError(error) {
      if (error?.code === 403) {
        this.forbidden = true
        toast.error('没有管理端权限，请使用管理员账号登录')
        return ''
      }
      const message = error?.message || '请求失败'
      toast.error(message)
      return message
    },

    resetAnnouncementDraft() {
      this.announcementDraft = EMPTY_ANNOUNCEMENT()
    },

    loadAnnouncementDraft(item) {
      this.announcementDraft = {
        id: item?.id ?? null,
        title: item?.title || '',
        content: item?.content || '',
        status: String(item?.status || 'DRAFT').toUpperCase() === 'PUBLISHED' ? 'PUBLISHED' : 'DRAFT',
      }
    },

    // ────────────────────────── 用户管理 ──────────────────────────

    async loadUsers(overrides = {}) {
      Object.assign(this, overrides)
      this.usersLoading = true
      this.usersError = ''
      const requestId = ++this._usersRequest
      try {
        const data = await adminApi.users({
          page: this.usersPage,
          size: this.usersSize,
          keyword: this.usersKeyword,
          status: this.usersStatus,
        })
        if (requestId !== this._usersRequest) return
        this.forbidden = false
        this.users = Array.isArray(data?.list) ? data.list : []
        this.usersTotal = Number(data?.total) || 0
        if (data?.page) this.usersPage = Number(data.page)
        if (data?.size) this.usersSize = Number(data.size)
      } catch (error) {
        if (requestId !== this._usersRequest) return
        this.users = []
        this.usersTotal = 0
        this.usersError = this.handleError(error)
      } finally {
        if (requestId === this._usersRequest) this.usersLoading = false
      }
    },

    searchUsers({ keyword = '', status = '' } = {}) {
      return this.loadUsers({ usersKeyword: keyword, usersStatus: status, usersPage: 1 })
    },

    changeUsersPage(page) {
      this.loadUsers({ usersPage: Math.min(Math.max(page, 1), this.usersTotalPages) })
    },

    async changeUserStatus(id, status) {
      this.statusBusy = true
      try {
        await adminApi.setUserStatus(id, status)
        this.forbidden = false
        toast.success(status === 'DISABLED' ? '已禁用该用户并吊销登录令牌' : '已启用该用户')
        await this.loadUsers()
        return true
      } catch (error) {
        this.handleError(error)
        return false
      } finally {
        this.statusBusy = false
      }
    },

    async changeUserRole(id, role) {
      this.userActionBusy = true
      try {
        await adminApi.setUserRole(id, role)
        this.forbidden = false
        toast.success(role === 'ADMIN' ? '已设为管理员' : '已调整为普通用户')
        await this.loadUsers()
        return true
      } catch (error) {
        this.handleError(error)
        return false
      } finally {
        this.userActionBusy = false
      }
    },

    async resetUserPassword(id, newPassword) {
      this.userActionBusy = true
      try {
        await adminApi.resetUserPassword(id, newPassword)
        this.forbidden = false
        toast.success('密码已重置，旧登录令牌已全部吊销')
        return true
      } catch (error) {
        this.handleError(error)
        return false
      } finally {
        this.userActionBusy = false
      }
    },

    async unlockUser(id) {
      this.userActionBusy = true
      try {
        await adminApi.unlockUser(id)
        this.forbidden = false
        toast.success('已解除该账号的登录失败锁定状态')
        return true
      } catch (error) {
        this.handleError(error)
        return false
      } finally {
        this.userActionBusy = false
      }
    },

    // ────────────────────────── 工具与服务配置中心 ──────────────────────────

    applyConfigPayload(data) {
      this.configServices = data?.services || null
      this.configTools = Array.isArray(data?.tools) ? data.tools : []
      if (data?.ingestionSummary) {
        this.ingestionSummary = data.ingestionSummary
      }
    },

    async loadConfig() {
      this.configLoading = true
      this.configError = ''
      const requestId = ++this._configRequest
      try {
        const data = await adminApi.getConfig()
        if (requestId !== this._configRequest) return
        this.forbidden = false
        this.applyConfigPayload(data)
      } catch (error) {
        if (requestId !== this._configRequest) return
        this.configError = this.handleError(error)
      } finally {
        if (requestId === this._configRequest) this.configLoading = false
      }
    },

    async saveServiceConfig(service, payload) {
      this.savingService = service
      try {
        const data = await adminApi.updateServiceConfig(service, payload)
        this.forbidden = false
        this.applyConfigPayload(data)
        toast.success(payload?.reset ? '已恢复默认配置' : '服务配置已热更新并立即生效')
        return true
      } catch (error) {
        this.handleError(error)
        return false
      } finally {
        this.savingService = ''
      }
    },

    async testService(service, payload) {
      this.testingService = service
      try {
        const res = await adminApi.testService(service, payload)
        this.forbidden = false
        const ok = res?.ok !== false
        const fallbackActive = Boolean(res?.fallbackActive)
        const msg = res?.message || (ok ? '连通正常' : '连通测试未通过')
        this.serviceTestResult = {
          ...this.serviceTestResult,
          [service]: { ok, fallbackActive, message: msg },
        }
        if (ok) {
          toast.success(msg)
        } else if (fallbackActive) {
          toast.warning(msg)
        } else {
          toast.error(msg)
        }
        return ok
      } catch (error) {
        const msg = error?.message || '连通测试失败'
        this.serviceTestResult = {
          ...this.serviceTestResult,
          [service]: { ok: false, fallbackActive: false, message: msg },
        }
        this.handleError(error)
        return false
      } finally {
        this.testingService = ''
      }
    },

    async fetchLlmModels(payload) {
      this.loadingLlmModels = true
      try {
        const data = await adminApi.fetchLlmModels(payload)
        this.forbidden = false
        const list = Array.isArray(data?.models) ? data.models : []
        this.llmModels = list
        if (list.length) {
          toast.success(`已拉取 ${list.length} 个可用模型，点击即可选用`)
        } else {
          toast.warning('该服务未返回可用模型列表，请手动填写模型名')
        }
        return list
      } catch (error) {
        this.handleError(error)
        return []
      } finally {
        this.loadingLlmModels = false
      }
    },

    async toggleTool(toolName, enabled) {
      this.togglingTool = toolName
      try {
        const data = await adminApi.updateToolStatus(toolName, enabled)
        this.forbidden = false
        this.applyConfigPayload(data)
        toast.success(enabled ? `已启用工具 ${toolName}` : `已停用工具 ${toolName}`)
        return true
      } catch (error) {
        this.handleError(error)
        return false
      } finally {
        this.togglingTool = ''
      }
    },

    async retryFailedKb() {
      this.retryingKb = true
      try {
        const data = await adminApi.retryFailedKb()
        this.forbidden = false
        if (data?.ingestionSummary) {
          this.ingestionSummary = data.ingestionSummary
        }
        const retried = Number(data?.retriedCount) || 0
        toast.success(retried > 0 ? `已重新派发 ${retried} 篇失败文档的入库任务` : '当前没有需要重试的失败文档')
        return true
      } catch (error) {
        this.handleError(error)
        return false
      } finally {
        this.retryingKb = false
      }
    },

    // ────────────────────────── 公告管理 ──────────────────────────

    async loadAnnouncements() {
      this.announcementsLoading = true
      this.announcementsError = ''
      const requestId = ++this._announcementsRequest
      try {
        const data = await adminApi.announcements()
        if (requestId !== this._announcementsRequest) return
        this.forbidden = false
        this.announcements = Array.isArray(data) ? data : []
      } catch (error) {
        if (requestId !== this._announcementsRequest) return
        this.announcements = []
        this.announcementsError = this.handleError(error)
      } finally {
        if (requestId === this._announcementsRequest) this.announcementsLoading = false
      }
    },

    async saveAnnouncement(payload) {
      const title = String(payload?.title || '').trim()
      if (!title) {
        toast.warning('标题不能为空')
        return false
      }
      const body = { title, content: String(payload?.content || ''), status: payload?.status || 'PUBLISHED' }
      if (payload?.id !== null && payload?.id !== undefined && payload?.id !== '') {
        body.id = Number(payload.id)
      }

      this.savingAnnouncement = true
      try {
        await adminApi.saveAnnouncement(body)
        this.forbidden = false
        toast.success(body.id ? '公告已更新' : '公告已发布')
        await this.loadAnnouncements()
        return true
      } catch (error) {
        this.handleError(error)
        return false
      } finally {
        this.savingAnnouncement = false
      }
    },

    async deleteAnnouncement(id) {
      this.deletingAnnouncement = true
      try {
        await adminApi.deleteAnnouncement(id)
        this.forbidden = false
        if (this.announcementDraft?.id === id) {
          this.resetAnnouncementDraft()
        }
        toast.success('公告已删除')
        await this.loadAnnouncements()
        return true
      } catch (error) {
        this.handleError(error)
        return false
      } finally {
        this.deletingAnnouncement = false
      }
    },

    // ────────────────────────── 用户反馈管理 ──────────────────────────

    async loadFeedbacks(overrides = {}) {
      Object.assign(this, overrides)
      this.feedbacksLoading = true
      this.feedbacksError = ''
      const requestId = ++this._feedbacksRequest
      try {
        const data = await adminApi.feedbacks({
          page: this.feedbacksPage,
          size: this.feedbacksSize,
          type: this.feedbacksType,
          status: this.feedbacksStatus,
        })
        if (requestId !== this._feedbacksRequest) return
        this.forbidden = false
        this.feedbacks = Array.isArray(data?.list) ? data.list : []
        this.feedbacksTotal = Number(data?.total) || 0
        if (data?.page) this.feedbacksPage = Number(data.page)
        if (data?.size) this.feedbacksSize = Number(data.size)
      } catch (error) {
        if (requestId !== this._feedbacksRequest) return
        this.feedbacks = []
        this.feedbacksTotal = 0
        this.feedbacksError = this.handleError(error)
      } finally {
        if (requestId === this._feedbacksRequest) this.feedbacksLoading = false
      }
    },

    searchFeedbacks({ type = '', status = '' } = {}) {
      return this.loadFeedbacks({ feedbacksType: type, feedbacksStatus: status, feedbacksPage: 1 })
    },

    changeFeedbacksPage(page) {
      this.loadFeedbacks({ feedbacksPage: Math.min(Math.max(page, 1), this.feedbacksTotalPages) })
    },

    async changeFeedbackStatus(id, status, reply) {
      this.feedbackStatusBusy = true
      try {
        await adminApi.setFeedbackStatus(id, status, reply)
        this.forbidden = false
        if (reply !== undefined) {
          toast.success(status === 'DONE' ? '回复已保存并标记为已处理' : '反馈备注已更新')
        } else {
          toast.success(status === 'DONE' ? '已标记为已处理' : '已重新打开该反馈')
        }
        await this.loadFeedbacks()
        return true
      } catch (error) {
        this.handleError(error)
        return false
      } finally {
        this.feedbackStatusBusy = false
      }
    },

    // ────────────────────────── 用量看板 ──────────────────────────

    async loadUsage(days = this.usageDays) {
      this.usageDays = USAGE_DAY_OPTIONS.includes(Number(days)) ? Number(days) : 7
      this.usageLoading = true
      this.usageError = ''
      const requestId = ++this._usageRequest
      try {
        const [summary, daily, byUser] = await Promise.all([
          adminApi.usageSummary(this.usageDays),
          adminApi.usageDaily(this.usageDays),
          adminApi.usageByUser(this.usageDays),
        ])
        if (requestId !== this._usageRequest) return
        this.forbidden = false
        this.usageSummary = summary || null
        this.usageDaily = Array.isArray(daily) ? daily : []
        this.usageByUser = Array.isArray(byUser) ? byUser : []
      } catch (error) {
        if (requestId !== this._usageRequest) return
        this.usageSummary = null
        this.usageDaily = []
        this.usageByUser = []
        this.usageError = this.handleError(error)
      } finally {
        if (requestId === this._usageRequest) this.usageLoading = false
      }
    },

    /** 各面板共用的"首次进入才加载"，避免切回 tab 时重复打接口 */
    loadForTab(tab) {
      if (tab === 'users' && !this.users.length && !this.usersLoading) return this.loadUsers()
      if (tab === 'config' && !this.configServices && !this.configLoading) return this.loadConfig()
      if (tab === 'announcements' && !this.announcements.length && !this.announcementsLoading) {
        return this.loadAnnouncements()
      }
      if (tab === 'feedbacks' && !this.feedbacks.length && !this.feedbacksLoading) {
        return this.loadFeedbacks()
      }
      if (tab === 'usage' && !this.usageSummary && !this.usageLoading) return this.loadUsage()
      return undefined
    },
  },
})
