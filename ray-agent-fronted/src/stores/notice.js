import { defineStore } from 'pinia'

import { adminApi } from '@/api/admin'
import { noticeApi } from '@/api/notice'
import { toast } from '@/composables/useToast'

/**
 * 公告 / 建议 store（右上角铃铛）
 *
 * 未读数单独维护：红点常驻顶栏，只依赖这一个数字；
 * 有未读时加载列表供公告弹窗使用；已读状态由服务端保存。
 */
export const useNoticeStore = defineStore('notice', {
  state: () => ({
    announcements: [],
    loading: false,
    error: '',
    unreadCount: 0,
    /** announcement | feedback */
    activeTab: 'announcement',
    submitting: false,
    publishing: false,
    feedbacks: [],
    feedbacksLoading: false,
    feedbacksError: '',
    /**
     * 竞态计数器（非渲染状态）：连点铃铛 / 快速切 tab 时，
     * 慢响应的旧列表不会覆盖新结果。
     */
    _listRequest: 0,
    _unreadRequest: 0,
    _feedbackRequest: 0,
    _userId: null,
    popupId: null,
    promptedIds: [],
  }),

  getters: {
    hasUnread: (state) => state.unreadCount > 0,
    popup: (state) => state.announcements.find((item) => String(item.id) === String(state.popupId) && !item.viewed) || null,
  },

  actions: {
    /** 切账号使旧请求失效，弹窗去重仅在当前标签页会话内按账号保存。 */
    syncUser(userId) {
      const owner = userId == null ? null : String(userId)
      if (this._userId === owner) return
      this._userId = owner
      this._listRequest += 1
      this._unreadRequest += 1
      this.announcements = []
      this.unreadCount = 0
      this.popupId = null
      this.error = ''
      this.loading = false
      this.feedbacks = []
      this.feedbacksError = ''
      this.feedbacksLoading = false
      this._feedbackRequest += 1
      this.promptedIds = []
      try {
        const ids = JSON.parse(sessionStorage.getItem(`ray.announcementPrompts.${owner}`) || '[]')
        if (Array.isArray(ids)) this.promptedIds = ids.map(String)
      } catch { /* 存储不可用时在内存中去重 */ }
    },

    offerNextPopup() {
      if (!this._userId || this.popup) return
      const item = this.announcements.find((row) => !row.viewed && !this.promptedIds.includes(String(row.id)))
      this.popupId = item?.id ?? null
      if (!item) return
      this.promptedIds.push(String(item.id))
      try {
        sessionStorage.setItem(`ray.announcementPrompts.${this._userId}`, JSON.stringify(this.promptedIds))
      } catch { /* 存储不可用时在内存中去重 */ }
    },

    dismissPopup() {
      // 关闭不等于已读，铃铛仍保留提示。
      this.popupId = null
    },

    async checkForAnnouncements() {
      if (!this._userId) return
      const owner = this._userId
      await this.loadUnreadCount()
      if (owner !== this._userId) return
      if (!this.hasUnread) { this.popupId = null; return }
      await this.loadAnnouncements()
      if (owner === this._userId && !this.error) this.offerNextPopup()
    },

    /** 只刷未读数：失败静默——红点是辅助信息，为它弹错误提示反而打扰 */
    async loadUnreadCount() {
      const requestId = ++this._unreadRequest
      try {
        const data = await noticeApi.unreadCount()
        if (requestId !== this._unreadRequest) return
        this.unreadCount = Number(data?.count) || 0
      } catch {
        /* 静默：红点不是关键路径 */
      }
    },

    async loadAnnouncements() {
      this.loading = true
      this.error = ''
      const requestId = ++this._listRequest
      try {
        const data = await noticeApi.list()
        if (requestId !== this._listRequest) return
        this.announcements = Array.isArray(data) ? data : []
        // 列表自带已读标记，用它校准红点，避免和 /unread-count 漂移
        this.unreadCount = this.announcements.filter((item) => !item.viewed).length
      } catch (error) {
        if (requestId !== this._listRequest) return
        this.announcements = []
        this.error = error?.message || '公告加载失败'
      } finally {
        if (requestId === this._listRequest) this.loading = false
      }
    },

    /**
     * 服务端确认后标记已读，失败时弹窗与红点保持原样，允许重试。
     */
    async markViewed(id) {
      const item = this.announcements.find((row) => String(row.id) === String(id))
      if (!item) return false
      if (item.viewed) return true
      const owner = this._userId
      try {
        await noticeApi.markViewed(id)
        if (owner !== this._userId) return false
        const current = this.announcements.find((row) => String(row.id) === String(id))
        if (current && !current.viewed) {
          current.viewed = true
          this.unreadCount = Math.max(0, this.unreadCount - 1)
        }
        return true
      } catch (error) {
        if (owner !== this._userId) return false
        toast.error(error?.message || '标记已读失败')
        return false
      }
    },

    async loadMyFeedbacks() {
      const requestId = ++this._feedbackRequest
      const owner = this._userId
      this.feedbacksLoading = true
      this.feedbacksError = ''
      try {
        const list = await noticeApi.myFeedbacks()
        if (requestId !== this._feedbackRequest || owner !== this._userId) return
        this.feedbacks = Array.isArray(list) ? list : []
      } catch (error) {
        if (requestId !== this._feedbackRequest || owner !== this._userId) return
        this.feedbacksError = error?.message || '历史反馈加载失败'
      } finally {
        if (requestId === this._feedbackRequest) this.feedbacksLoading = false
      }
    },

    /**
     * 提交建议 / BUG 反馈
     * @returns {boolean} 是否成功（调用方据此决定要不要清空输入框）
     */
    async submitFeedback(content) {
      const text = String(content || '').trim()
      if (!text) {
        toast.warning('请先填写建议内容')
        return false
      }
      this.submitting = true
      try {
        await noticeApi.submitFeedback({ type: 'SUGGESTION', content: text })
        toast.success('提交成功，感谢你的反馈！')
        await this.loadMyFeedbacks()
        return true
      } catch (error) {
        toast.error(error?.message || '提交失败，请稍后重试')
        return false
      } finally {
        this.submitting = false
      }
    },

    /** 管理员在铃铛里新增公告：复用管理端写接口，成功后刷新列表 */
    async publishAnnouncement({ title, content }) {
      const name = String(title || '').trim()
      if (!name) {
        toast.warning('标题不能为空')
        return false
      }
      this.publishing = true
      try {
        await adminApi.saveAnnouncement({
          title: name,
          content: String(content || ''),
          status: 'PUBLISHED',
        })
        toast.success('公告已发布')
        await this.loadAnnouncements()
        return true
      } catch (error) {
        toast.error(error?.message || '发布失败')
        return false
      } finally {
        this.publishing = false
      }
    },

    setActiveTab(tab) {
      if (tab === 'announcement' || tab === 'feedback') this.activeTab = tab
    },
  },
})
