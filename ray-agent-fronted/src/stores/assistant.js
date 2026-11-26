import { defineStore } from 'pinia'
import { assistantApi } from '@/api/assistant'
import { useAuthStore } from '@/stores/auth'
import defaultAvatar from '@/assets/rayagent-avatar.jpg'

const pendingLoads = new WeakMap()
export const useAssistantStore = defineStore('assistant', {
  state: () => ({
    ownerId: null, name: 'RayAgent', avatarId: null, avatarUrl: '',
    ready: false, loading: false, busy: false, error: '', avatarError: '', epoch: 0, imageVersion: 0,
  }),
  getters: { avatarSrc: state => state.avatarUrl || defaultAvatar },
  actions: {
    reset() {
      if (this.avatarUrl) URL.revokeObjectURL(this.avatarUrl)
      this.epoch += 1
      this.imageVersion += 1
      this.ownerId = null
      this.name = 'RayAgent'
      this.avatarId = null
      this.avatarUrl = ''
      this.ready = false
      this.loading = false
      this.busy = false
      this.error = ''
      this.avatarError = ''
      pendingLoads.delete(this)
    },
    _current(owner, epoch) {
      return this.ownerId === owner && this.epoch === epoch && useAuthStore().user?.userId === owner
    },
    async _apply(profile, owner, epoch) {
      if (!this._current(owner, epoch)) return
      this.name = profile?.name || 'RayAgent'
      const id = profile?.avatarId || null
      if (this.avatarId === id && this.avatarUrl) return
      const version = ++this.imageVersion
      if (this.avatarUrl) URL.revokeObjectURL(this.avatarUrl)
      this.avatarUrl = ''
      this.avatarId = id
      this.avatarError = ''
      if (!id) return
      try {
        const blob = await assistantApi.avatar(id)
        if (!this._current(owner, epoch) || this.imageVersion !== version) return
        this.avatarUrl = URL.createObjectURL(blob)
      } catch (error) {
        if (this._current(owner, epoch) && this.imageVersion === version) this.avatarError = error.message || '头像加载失败'
      }
    },
    async load({ force = false } = {}) {
      const owner = useAuthStore().user?.userId
      if (!owner) { this.reset(); return }
      if (this.ownerId !== owner) { this.reset(); this.ownerId = owner }
      if (this.ready && !force) return
      if (pendingLoads.has(this)) return pendingLoads.get(this)
      const epoch = this.epoch
      this.loading = true
      this.error = ''
      const request = (async () => {
        try {
          const profile = await assistantApi.get()
          await this._apply(profile, owner, epoch)
          if (this._current(owner, epoch)) this.ready = true
        } catch (error) {
          if (this._current(owner, epoch)) this.error = error.message || 'AI显示设置加载失败'
        } finally {
          if (this._current(owner, epoch)) this.loading = false
        }
      })()
      pendingLoads.set(this, request)
      try { return await request }
      finally { if (pendingLoads.get(this) === request) pendingLoads.delete(this) }
    },
    async _save(action) {
      const owner = this.ownerId, epoch = this.epoch
      if (!this._current(owner, epoch)) throw new Error('登录状态已变化，请刷新后重试')
      if (this.busy) throw new Error('请等待当前设置保存完成')
      this.busy = true
      try { await this._apply(await action(), owner, epoch) }
      finally { if (this._current(owner, epoch)) this.busy = false }
    },
    rename(name) { return this._save(() => assistantApi.rename(name)) },
    upload(file) { return this._save(() => assistantApi.upload(file)) },
    resetAvatar() { return this._save(() => assistantApi.resetAvatar()) },
    useDefaultAvatar() {
      if (this.avatarUrl) URL.revokeObjectURL(this.avatarUrl)
      this.avatarUrl = ''
    },
  },
})
