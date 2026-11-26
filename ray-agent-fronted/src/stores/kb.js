import { defineStore } from 'pinia'

import { kbApi } from '@/api/kb'
import { askConfirm } from '@/composables/useConfirm'
import { toast } from '@/composables/useToast'
import { useAuthStore } from '@/stores/auth'
import { formatSize } from '@/utils/kb-format'

/** 解析中的状态：这些状态的文档需要轮询刷新（旧版刷新时机是上传后手动点，这里统一成轮询） */
export const PENDING_STATUSES = ['PENDING', 'PARSING']
export const KB_MAX_UPLOAD_SIZE = 20 * 1024 * 1024
export const KB_ACCEPT = ['.pdf', '.docx', '.txt', '.md', '.markdown']

/** 被覆盖上传的文档：待用户在界面上确认「是否覆盖同名文档」 */
function makePendingOverwrite(file, tag) {
  return { file, tag: tag || '', name: file.name, size: file.size || 0 }
}

/**
 * 知识库 store
 *
 * 跨模块契约（对话流的引用卡片会直接调用）：
 *   state:   docs / tags / loading / total / activeDoc / activeChunkId / highlightText
 *   actions: loadDocs / loadTags / openChunk / upload / remove
 *
 * 为什么把「定位信息」放在 store 而不是视图 props：
 * 引用卡片在对话页触发 openChunk 后可能立刻路由到知识库页，
 * 视图挂载时才能读到这份定位意图并自动展开分片面板。
 */
export const useKbStore = defineStore('kb', {
  state: () => ({
    docs: [],
    tags: [],
    loading: false,
    /** 当前查询命中的总条数（用于分页） */
    total: 0,

    // ── 分片面板 + 命中定位 ──
    /** 当前查看的文档 { id, title, fileName, tag } */
    activeDoc: null,
    /** 引用卡片要定位的分片 ID */
    activeChunkId: null,
    /** 引用片段的原文，用于在分片内做二次高亮 */
    highlightText: '',
    chunks: [],
    chunksLoading: false,
    chunkError: '',

    /** 覆盖确认（后端 409「已存在同名文档」） */
    pendingOverwrite: null,
    overwriting: false,
    retryingTaskId: null,

    // ── 查询条件与分页（视图双向绑定，单用户上限 20 篇，默认拉 50 避免侧栏第 11~20 篇不可见） ──
    query: { keyword: '', page: 1, size: 50, sortBy: 'created_at', order: 'desc' },

    /** 每次打开分片面板自增，保证「同一分片再次被引用」也能重新滚动高亮 */
    _chunkNonce: 0,
  }),

  getters: {
    /** 待落库的解析中数量：>0 才需要轮询，避免空转请求 */
    parsingCount: (state) => state.docs.filter((doc) => doc.processing || PENDING_STATUSES.includes(doc.status)).length,
    /** 分片面板是否可见 */
    chunkPanelOpen: (state) => Boolean(state.activeDoc),
    totalPages: (state) => Math.max(1, Math.ceil(state.total / (state.query.size || 50))),
  },

  actions: {
    /**
     * 文档列表（分页 + 关键字 + 排序）
     * 注意：后端的 PageResult 字段是 records，不是 list/items。
     */
    async loadDocs(params = {}) {
      Object.assign(this.query, params)
      this.loading = true
      try {
        const auth = useAuthStore()
        const page = await kbApi.list(auth.user?.userId ?? 1, this.query)
        this.docs = page?.records || []
        this.total = Number(page?.total ?? 0)
      } catch (error) {
        this.docs = []
        this.total = 0
        throw error
      } finally {
        this.loading = false
      }
    },

    /** 标签列表（含别名分组：group 缺省等于 tag 自身） */
    async loadTags() {
      try {
        const auth = useAuthStore()
        const list = await kbApi.tags(auth.user?.userId ?? 1)
        this.tags = Array.isArray(list) ? list : []
      } catch {
        // 标签失败不该挡住文档列表：静默降级，界面照常可用
        this.tags = []
      }
    },

    /**
     * 上传文档
     *
     * 命中后端 409（已存在同名文档）时不直接报错，
     * 而是把这一票挂到 pendingOverwrite 上，交给视图弹确认框后带 overwrite=true 重传——
     * 覆盖会保持文档 ID 不变，历史引用仍然有效。
     *
     * @returns {{ ok: boolean, conflict?: boolean, chunkCount?: number, documentId?: number }}
     */
    async upload(file, { tag = '', overwrite = false } = {}) {
      const auth = useAuthStore()
      const userId = auth.user?.userId ?? 1
      try {
        const result = await kbApi.upload({ file, userId, tag, overwrite })
        this.pendingOverwrite = null
        await this.loadDocs()
        this.loadTags()
        return { ok: true, documentId: result?.documentId, taskId: result?.taskId, chunkCount: result?.chunkCount ?? 0 }
      } catch (error) {
        if (error?.code === 409 && !overwrite) {
          this.pendingOverwrite = makePendingOverwrite(file, tag)
          return { ok: false, conflict: true }
        }
        throw error
      }
    },

    async retryTask(taskId, docId = null) {
      const lockKey = taskId || docId
      if (!lockKey || this.retryingTaskId) return
      this.retryingTaskId = lockKey
      try {
        const auth = useAuthStore()
        const userId = auth.user?.userId ?? 1
        if (taskId) {
          try {
            await kbApi.retryTask(taskId, userId)
          } catch (retryErr) {
            if (docId) {
              await kbApi.restore(docId, userId)
            } else {
              throw retryErr
            }
          }
        } else if (docId) {
          await kbApi.restore(docId, userId)
        }
        await this.loadDocs()
        toast.success('已重新受理，等待处理')
      } catch (error) {
        toast.error(error?.message || '重试失败')
      } finally {
        this.retryingTaskId = null
      }
    },

    /** 用户在确认框里点了「覆盖」：带 overwrite=true 重传，结束后清空这一票 */
    async confirmOverwrite() {
      const pending = this.pendingOverwrite
      if (!pending) return { ok: false }
      this.overwriting = true
      try {
        return await this.upload(pending.file, { tag: pending.tag, overwrite: true })
      } finally {
        this.overwriting = false
        this.pendingOverwrite = null
      }
    },

    /** 用户放弃覆盖 */
    cancelOverwrite() {
      this.pendingOverwrite = null
    },

    /**
     * 批量校验并上传文档至知识库（供拖拽上传与侧栏上传共用）
     */
    async uploadFiles(files, { tag = '' } = {}) {
      const list = Array.from(files || [])
      if (!list.length) return

      for (const file of list) {
        const dot = file.name.lastIndexOf('.')
        const ext = dot < 0 ? '' : file.name.slice(dot).toLowerCase()
        if (!KB_ACCEPT.includes(ext)) {
          toast.error(`「${file.name}」不支持该格式（${ext || '无扩展名'}），仅支持 ${KB_ACCEPT.join(' / ')}`)
          continue
        }
        if (file.size > KB_MAX_UPLOAD_SIZE) {
          toast.error(`「${file.name}」体积 ${formatSize(file.size)} 超过上限 ${formatSize(KB_MAX_UPLOAD_SIZE)}`)
          continue
        }

        try {
          const result = await this.upload(file, { tag })
          if (result.conflict) {
            const ok = await askConfirm({
              title: '已存在同名文档',
              message: `「${file.name}」已存在，是否覆盖？新内容处理成功后替换原文档，处理失败时旧内容仍可使用。`,
              confirmText: '覆盖上传',
              danger: true,
            })
            if (!ok) {
              this.cancelOverwrite()
              toast.info(`已取消上传「${file.name}」`)
              continue
            }
            const overwritten = await this.confirmOverwrite()
            if (overwritten.ok) {
              if (overwritten.chunkCount) {
                toast.success(`已覆盖「${file.name}」（${overwritten.chunkCount} 个分片）`)
              } else {
                toast.success(`已受理覆盖「${file.name}」，等待处理`)
              }
            }
            continue
          }

          if (result.chunkCount) {
            toast.success(`已导入「${file.name}」（${result.chunkCount} 个分片）`)
          } else {
            toast.success(`已受理「${file.name}」，等待处理`)
          }
        } catch (error) {
          toast.error(error?.message || `上传「${file.name}」失败`)
        }
      }
    },

    /** 删除文档：分片由后端一并清除，这里只负责本地状态与提示 */
    async remove(id) {
      const auth = useAuthStore()
      try {
        await kbApi.remove(id, auth.user?.userId ?? 1)
        toast.success('文档已删除')
        // 删掉的正好是分片面板里的文档时，顺手关掉面板，避免看到幽灵内容
        if (this.activeDoc?.id === id) this.closeChunks()
        await this.loadDocs()
        this.loadTags()
        return true
      } catch (error) {
        toast.error(error?.message || '删除失败')
        return false
      }
    },

    /** 改文档标签：标题与标签分离（F-53），改完刷新标签体系 */
    async updateDocTag(id, tag) {
      const auth = useAuthStore()
      try {
        await kbApi.updateTag(id, auth.user?.userId ?? 1, tag)
        const doc = this.docs.find((item) => item.id === id)
        if (doc) doc.tag = tag
        if (this.activeDoc?.id === id) this.activeDoc.tag = tag
        toast.success('标签已更新')
        this.loadTags()
        return true
      } catch (error) {
        toast.error(error?.message || '标签更新失败')
        return false
      }
    },

    /** 更新文档标题、标签及重要度权重（docWeight: 0.5 ~ 2.0） */
    async updateDocMeta(id, payload = {}) {
      const auth = useAuthStore()
      try {
        const res = await kbApi.updateMeta(id, auth.user?.userId ?? 1, payload)
        const doc = this.docs.find((item) => item.id === id)
        if (doc) {
          if (res?.title != null) doc.title = res.title
          if (res?.tag != null) doc.tag = res.tag
          if (res?.docWeight != null) doc.docWeight = res.docWeight
        }
        if (this.activeDoc?.id === id) {
          if (res?.title != null) this.activeDoc.title = res.title
          if (res?.tag != null) this.activeDoc.tag = res.tag
        }
        toast.success('文档信息已更新')
        if (payload.tag) this.loadTags()
        return true
      } catch (error) {
        toast.error(error?.message || '文档信息更新失败')
        return false
      }
    },

    /** 拉取文档完整提取文本 */
    async fetchFullText(id) {
      const auth = useAuthStore()
      return kbApi.fullText(id, auth.user?.userId ?? 1)
    },

    /** 别名合并：多个标签归入同一 group，作用域按组生效 */
    async mergeTagAliases(group, names) {
      const auth = useAuthStore()
      try {
        await kbApi.mergeTags(auth.user?.userId ?? 1, group, names)
        toast.success(`已将 ${names.length + 1} 个标签合并到「${group}」组`)
        await this.loadTags()
        return true
      } catch (error) {
        toast.error(error?.message || '标签合并失败')
        return false
      }
    },

    /**
     * 跨模块入口：记录「要打开哪个文档的哪个分片」
     * 只写定位信息；真正的加载由分片面板/视图 watch 触发，避免在非知识库页面发起请求。
     */
    openChunk(documentId, chunkId = null, hitText = '') {
      const known = this.docs.find((doc) => doc.id === documentId)
      this.activeDoc = {
        id: documentId,
        title: known?.title || known?.fileName || `文档 #${documentId}`,
        fileName: known?.fileName || '',
        tag: known?.tag || '',
      }
      this.activeChunkId = chunkId ?? null
      this.highlightText = hitText || ''
      this.chunks = []
      this.chunkError = ''
    },

    /** 打开/切换文档的分片（拿到后端返回的权威标题后再回填 activeDoc） */
    async openChunks(documentId, chunkId = null, hitText = '') {
      this.openChunk(documentId, chunkId, hitText)
      this.chunksLoading = true
      this.chunkError = ''
      try {
        const auth = useAuthStore()
        const data = await kbApi.chunks(documentId, auth.user?.userId ?? 1)
        this.chunks = data?.chunks || []
        this.activeDoc = {
          id: data?.documentId ?? documentId,
          title: data?.title || this.activeDoc?.title || `文档 #${documentId}`,
          fileName: data?.fileName || '',
          tag: data?.tag || '',
        }
      } catch (error) {
        this.chunks = []
        this.chunkError = error?.message || '分片加载失败'
      } finally {
        this.chunksLoading = false
        // 加载完成后再自增，视图据此重新滚动/高亮（同分片重复引用也能再次定位）
        this._chunkNonce += 1
      }
    },

    /** 只关面板不清定位：再次打开还能回到同一分片 */
    closeChunks() {
      this.activeDoc = null
      this.chunks = []
      this.chunkError = ''
    },

    /** 抹掉定位意图（视图卸载时调用，避免下次进页面又自动弹面板） */
    clearHighlight() {
      this.activeChunkId = null
      this.highlightText = ''
      this._chunkNonce = 0
    },
  },
})
