import { defineStore } from 'pinia'

import { sessionApi } from '@/api/session'
import { toast } from '@/composables/useToast'
import router from '@/router'
import { useAuthStore } from '@/stores/auth'
import { useChatStore } from '@/stores/chat'
import { useUiStore } from '@/stores/ui'

/**
 * 会话侧边栏状态
 *
 * 为什么把「取数 + 本地状态 + toast」都放在 store：
 * 侧边栏（SessionList）和对话流（ChatView）都要读写同一份会话列表，
 * 放在 store 里两边共享，避免组件之间互相 props/emit 传状态。
 *
 * filter 用内部小写枚举（active / archived / all），转成后端用的
 * ACTIVE / ARCHIVED / all 只在这一处发生，组件不需要知道后端枚举。
 */
const STATUS_MAP = { active: 'ACTIVE', archived: 'ARCHIVED', all: 'all' }

/** id 可能是数字（接口）也可能是字符串（路由参数），统一按字符串比较 */
function sameId(a, b) {
  return a != null && b != null && String(a) === String(b)
}

let loadPromise = null

export const useSessionStore = defineStore('session', {
  state: () => ({
    items: [],
    loading: false,
    loaded: false,
    /** active | archived | all */
    filter: 'active',
    /** agent | kb | all：侧边栏按当前模式只显示本模式的会话 */
    modeFilter: 'agent',
    keyword: '',
    currentId: null,
    /** 拉列表失败的原因；有值时侧边栏展示内联错误 + 重试按钮 */
    error: '',
  }),

  getters: {
    /** 关键字（客户端过滤标题）+ 状态 + 模式过滤后的结果，顺序沿用后端（更新时间倒序） */
    filtered: (state) => {
      const keyword = state.keyword.trim().toLowerCase()
      return state.items.filter((item) => {
        // 模式过滤：接口不支持按 mode 过滤，且会话量不大，前端过滤足够
        if (state.modeFilter !== 'all') {
          const mode = String(item.mode || '').toLowerCase()
          if (mode !== state.modeFilter) return false
        }
        const archived = item.status === 'ARCHIVED'
        if (state.filter === 'active' && archived) return false
        if (state.filter === 'archived' && !archived) return false
        // 标题可能为 null（新建后尚未生成标题），统一 String() 兜底避免抛错
        if (keyword && !String(item.title || '').toLowerCase().includes(keyword)) return false
        return true
      })
    },
  },

  actions: {
    setFilter(filter) {
      if (STATUS_MAP[filter]) this.filter = filter
    },

    /** 由侧边栏按当前模式调用 */
    setModeFilter(mode) {
      this.modeFilter = mode || 'agent'
    },

    setKeyword(keyword) {
      this.keyword = keyword ?? ''
    },

    /** 由路由同步过来的选中项（点击列表、直接输 URL、前进后退都走这里） */
    setCurrent(id) {
      this.currentId = id == null || id === '' ? null : id
    },

    /**
     * 拉取会话列表
     *
     * 不用 loading 覆盖式清空 items：刷新时保留旧数据，组件侧只在
     * 首次加载（items 为空）时显示骨架，避免每次归档后列表闪一下。
     */
    async load() {
      if (loadPromise) return loadPromise
      this.loading = true
      this.error = ''
      loadPromise = (async () => {
        try {
          const auth = useAuthStore()
          const list = await sessionApi.list(auth.user?.userId, STATUS_MAP[this.filter])
          this.items = Array.isArray(list) ? list : []
          this.loaded = true
        } catch (error) {
          // http 层已把 code != 200 统一转成 ApiError，message 可直接展示
          this.error = error?.message || '会话列表加载失败'
          toast.error(this.error)
        } finally {
          this.loading = false
          loadPromise = null
        }
      })()
      return loadPromise
    },

    /** 语义化别名：改删归档之后、SSE 拿到新会话之后都调它 */
    refresh() {
      return this.load()
    },

    /**
     * 新建会话
     * @returns {Promise<object>} 后端返回的会话 DTO
     * 失败时既 toast 也继续抛出：调用方靠 reject 收尾（停 loading / 恢复输入框），
     * 但不需要再弹一次 toast，避免同一条错误提示两遍。
     */
    async create({ mode = 'agent', title, scopeTag } = {}) {
      const auth = useAuthStore()
      try {
        const created = await sessionApi.create({
          userId: auth.user?.userId,
          mode,
          title,
          scopeTag,
        })
        // 本地先插到最前，侧边栏立刻可见；随后由调用方或 refresh() 校正顺序
        if (created?.id != null) {
          this.items = [created, ...this.items.filter((item) => !sameId(item.id, created.id))]
        }
        return created
      } catch (error) {
        toast.error(error?.message || '新建会话失败')
        throw error
      }
    },

    /** 点击会话：记住选中项并跳到 /chat/:sessionId，历史消息由 ChatView 按路由参数加载 */
    open(id) {
      this.currentId = id
      const item = this.items.find((candidate) => sameId(candidate.id, id))
      const mode = String(item?.mode || this.modeFilter || 'agent').toLowerCase()
      const routeName = mode === 'kb' ? 'kb' : 'chat'
      const ui = useUiStore()
      // 移动端侧边栏是抽屉式浮层，选完会话要收起来，否则挡住了对话区
      ui.closeSidebarOnMobile()
      return router.push({ name: routeName, params: { sessionId: String(id) } })
    },

    async archive(id) {
      const auth = useAuthStore()
      try {
        await sessionApi.archive(id, auth.user?.userId)
        const item = this.items.find((it) => sameId(it.id, id))
        // 先本地改状态：即便随后的刷新失败，界面也已经反映了归档结果
        if (item) item.status = 'ARCHIVED'
        // 选中项被归档后取消高亮；不强制跳转，用户可能还想继续看这次对话内容
        if (sameId(this.currentId, id)) this.currentId = null
        toast.success('已归档')
        await this.load()
      } catch (error) {
        toast.error(error?.message || '归档失败')
      }
    },

    async unarchive(id) {
      const auth = useAuthStore()
      try {
        await sessionApi.unarchive(id, auth.user?.userId)
        const item = this.items.find((it) => sameId(it.id, id))
        if (item) item.status = 'ACTIVE'
        toast.success('已恢复到进行中')
        await this.load()
      } catch (error) {
        toast.error(error?.message || '恢复失败')
      }
    },

    async rename(id, title) {
      const trimmed = String(title || '').trim()
      if (!trimmed) {
        toast.warning('会话标题不能为空')
        return false
      }
      const auth = useAuthStore()
      try {
        const updated = await sessionApi.rename(id, trimmed, auth.user?.userId)
        this.patch(id, { title: updated?.title || trimmed })
        toast.success('标题已更新')
        return true
      } catch (error) {
        toast.error(error?.message || '重命名失败')
        return false
      }
    },

    async remove(id) {
      const auth = useAuthStore()
      try {
        await sessionApi.remove(id, auth.user?.userId)
        // 切会话不再中断流，所以删除时必须显式掐掉它还在跑的流，
        // 否则流收尾会把已删除的会话重新写回侧边栏。动态取 store：chat.js 也依赖本模块，避免顶层循环。
        useChatStore().discard(id)
        this.items = this.items.filter((item) => !sameId(item.id, id))
        const wasCurrent = sameId(this.currentId, id)
        if (wasCurrent) this.currentId = null
        toast.success('会话已删除')
        await this.load()
        // 正在看的就是被删掉的会话，留在 /chat/:id 只会一直 404，回新对话页
        if (wasCurrent && sameId(router.currentRoute.value.params.sessionId, id)) {
          router.push({ name: this.modeFilter === 'kb' ? 'kb' : 'chat' })
        }
      } catch (error) {
        toast.error(error?.message || '删除失败')
      }
    },

    /**
     * 本地更新某一项（对话流拿到 session_id 后补标题等）
     *
     * 为什么找不到就插入：首轮 SSE 才回传 session_id，此时用户可能没刷新过列表，
     * upsert 一下侧边栏就能立刻出现这条会话，不必额外发一次请求。
     *
     * ⚠️ 这里**不**给 mode 兜底默认值：调用方必须把它知道的真实模式传进来
     * （见 chat.js 的 SSE session 事件）。早期版本硬编码 `mode: 'agent'`，
     * 结果在知识库模式新建的会话被本地插成 agent，从知识库列表里凭空消失、
     * 跑到智能问答列表里去（filtered getter 按 item.mode 过滤）。
     */
    patch(id, data) {
      if (id == null || !data) return
      const index = this.items.findIndex((item) => sameId(item.id, id))
      if (index >= 0) {
        this.items[index] = { ...this.items[index], ...data }
      } else {
        this.items.unshift({ id, status: 'ACTIVE', title: '', ...data })
      }
    },
  },
})
