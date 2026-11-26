import { defineStore } from 'pinia'

import { authApi } from '@/api/auth'
import { clearToken, readToken, writeToken } from '@/api/http'
import { toast } from '@/composables/useToast'
import { customAvatarId } from '@/utils/avatars'

const USER_KEY = 'ray.user'

function readCachedUser() {
  try {
    const raw = localStorage.getItem(USER_KEY)
    return raw ? JSON.parse(raw) : null
  } catch {
    return null
  }
}

/**
 * 登录态
 *
 * - 令牌按"记住我"落在 localStorage / sessionStorage，刷新后自动恢复；
 * - 启动时用 /auth/me 校验一次，令牌失效即刻清理；
 * - 被踢下线（401）由 http 层回调 reset()，路由守卫再把人送回登录页。
 */
export const useAuthStore = defineStore('auth', {
  state: () => ({
    token: readToken(),
    user: readCachedUser(),
    /** 已尝试过恢复登录态（避免守卫误判） */
    ready: false,
    loading: false,
    /** 连续失败后后端要求图形验证码 */
    captchaRequired: false,
    avatarUrl: '', avatarKey: '', avatarVersion: 0, avatarLoading: false, avatarError: '',
  }),

  getters: {
    isLoggedIn: (state) => Boolean(state.token),
    isAdmin: (state) => state.user?.role === 'ADMIN',
    /** 展示名：昵称优先，回退用户名/邮箱 */
    displayName: (state) =>
      state.user?.nickname || state.user?.username || state.user?.email || '未登录',
  },

  actions: {
    persist(user, token, remember) {
      this.clearAvatar()
      if (token) writeToken(token, remember)
      this.token = token || readToken()
      this.user = user
      if (user) {
        localStorage.setItem(USER_KEY, JSON.stringify(user))
      } else {
        localStorage.removeItem(USER_KEY)
      }
    },

    /** 清空本地登录态（被踢下线 / 主动退出） */
    reset() {
      this.clearAvatar()
      clearToken()
      this.token = ''
      this.user = null
    },

    /** account 可以是邮箱也可以是用户名 */
    async login({ account, password, captchaId, captchaCode, remember = true }) {
      this.loading = true
      try {
        const data = await authApi.login({ account, password, captchaId, captchaCode, rememberMe: remember })
        this.captchaRequired = false
        this.persist(this._pickUser(data), data.token, remember)
        return data
      } catch (error) {
        if (error?.data?.captchaRequired) {
          this.captchaRequired = true
        }
        throw error
      } finally {
        this.loading = false
      }
    },

    async register({ username, email, password, code, remember = true }) {
      this.loading = true
      try {
        const data = await authApi.register({ username, email, password, code })
        this.persist(this._pickUser(data), data.token, remember)
        return data
      } finally {
        this.loading = false
      }
    },

    async logout({ silent = false } = {}) {
      try {
        if (this.token) await authApi.logout()
      } catch {
        // 退出失败也要清本地，避免卡在假登录态
      } finally {
        this.reset()
        if (!silent) toast.info('已退出登录')
      }
    },

    /** 应用启动时恢复登录态；令牌无效则静默清理 */
    async bootstrap() {
      if (this.ready) return
      if (!this.token) {
        this.ready = true
        return
      }
      try {
        const data = await authApi.me()
        this.user = this._pickUser(data)
        localStorage.setItem(USER_KEY, JSON.stringify(this.user))
      } catch {
        this.reset()
      } finally {
        this.ready = true
      }
    },

    /** 统一抽取用户字段（login / register / me / 资料接口共用） */
    _pickUser(data) {
      return {
        userId: data.userId,
        username: data.username,
        email: data.email,
        nickname: data.nickname ?? null,
        avatar: data.avatar ?? null,
        role: data.role,
      }
    },

    /** 更新资料（昵称 / 头像）：成功后同步本地缓存 */
    async updateProfile({ nickname, avatar } = {}) {
      const owner = this.user?.userId, token = this.token
      const data = await authApi.updateProfile({ nickname, avatar })
      if (this.user?.userId !== owner || this.token !== token) throw new Error('登录状态已变化，请重新操作')
      this.user = this._pickUser(data)
      localStorage.setItem(USER_KEY, JSON.stringify(this.user))
      return this.user
    },

    clearAvatar() {
      this.avatarVersion += 1
      if (this.avatarUrl) URL.revokeObjectURL(this.avatarUrl)
      this.avatarUrl = ''; this.avatarKey = ''; this.avatarLoading = false; this.avatarError = ''
    },
    async loadAvatar({force = false} = {}) {
      const owner = this.user?.userId, marker = this.user?.avatar, id = customAvatarId(marker)
      if (!owner || !id) { this.clearAvatar(); return }
      const key = `${owner}:${id}`
      if (!force && this.avatarKey === key && (this.avatarUrl || this.avatarLoading)) return
      this.clearAvatar()
      const version = this.avatarVersion
      this.avatarKey = key; this.avatarLoading = true
      const current = () => this.avatarVersion === version && this.user?.userId === owner && this.user?.avatar === marker
      try {
        const blob = await authApi.avatar(id)
        if (current()) this.avatarUrl = URL.createObjectURL(blob)
      } catch (error) { if (current()) this.avatarError = error.message || '用户头像加载失败' }
      finally { if (current()) this.avatarLoading = false }
    },
    useDefaultAvatar() {
      if (this.avatarUrl) URL.revokeObjectURL(this.avatarUrl)
      this.avatarUrl = ''; this.avatarError = '用户头像加载失败，请重新上传或重试'
    },
    async _saveAvatar(action) {
      const owner = this.user?.userId, token = this.token
      if (!owner) throw new Error('请先登录')
      const data = await action()
      if (this.user?.userId !== owner || this.token !== token) throw new Error('登录状态已变化，请重新操作')
      this.user = this._pickUser(data)
      localStorage.setItem(USER_KEY, JSON.stringify(this.user))
      await this.loadAvatar()
      return this.user
    },
    uploadAvatar(file) { return this._saveAvatar(() => authApi.uploadAvatar(file)) },
    selectAvatarPreset(id) { return this._saveAvatar(() => authApi.selectAvatarPreset(id)) },

    /** 换绑邮箱：成功后同步本地缓存 */
    async changeEmail({ email, code }) {
      const data = await authApi.changeEmail({ email, code })
      this.user = this._pickUser(data)
      localStorage.setItem(USER_KEY, JSON.stringify(this.user))
      return this.user
    },
  },
})
