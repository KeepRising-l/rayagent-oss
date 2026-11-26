import { defineStore } from 'pinia'

import { authApi } from '@/api/auth'

/**
 * 模型服务（BYOK）状态
 *
 * configured 三态：null = 还没查过 / true = 已配置 / false = 未配置。
 * ChatView 用它做硬门槛：未配置时不能发起任何对话。
 */
let inflightPromise = null

export const useLlmStore = defineStore('llm', {
  state: () => ({
    configured: null,
    personalConfigured: false,
    usingSystemDefault: false,
    systemDefaultModel: '',
    baseUrl: '',
    model: '',
    maskedKey: '',
    loading: false,
  }),

  actions: {
    /** 已查过配置则直接返回，避免每次从设置/管理端切回对话页都重新阻塞请求一次 */
    async ensureLoaded() {
      if (this.configured !== null) return
      return this.refresh()
    },

    /** 查一次当前配置；失败按未配置处理（后端是唯一真相） */
    async refresh() {
      if (inflightPromise) return inflightPromise
      this.loading = true
      inflightPromise = (async () => {
        try {
          const view = await authApi.llmConfig()
          this.applySaved(view)
        } catch {
          this.configured = false
          this.personalConfigured = false
          this.usingSystemDefault = false
          this.systemDefaultModel = ''
        } finally {
          this.loading = false
          inflightPromise = null
        }
      })()
      return inflightPromise
    },

    /** 保存成功后由设置页调用，同步本地视图 */
    applySaved(view) {
      this.configured = Boolean(view?.configured)
      this.personalConfigured = view?.personalConfigured ?? Boolean(view?.configured && !view?.usingSystemDefault)
      this.usingSystemDefault = Boolean(view?.usingSystemDefault)
      this.systemDefaultModel = view?.systemDefaultModel || ''
      this.baseUrl = view?.baseUrl || ''
      this.model = view?.model || ''
      this.maskedKey = view?.apiKeyMasked || ''
    },
  },
})
