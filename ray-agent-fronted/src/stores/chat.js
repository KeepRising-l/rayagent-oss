import { defineStore } from 'pinia'

import { chatTransferApi, knowledgeWriteApi, steerChat, streamChat } from '@/api/chat'
import { api } from '@/api/http'
import { toast } from '@/composables/useToast'
import { useAuthStore } from '@/stores/auth'
import { useKbStore } from '@/stores/kb'
import { useSessionStore } from '@/stores/session'
import { useUiStore } from '@/stores/ui'
import { isLowConfidence, parseCitations } from '@/utils/citations'
import { markdownToPlainText } from '@/utils/markdown'
import { attachmentQuestion, parseAttachments } from '@/utils/attachments'

/**
 * 会话 store / 知识库 store 的取用封装
 *
 * 为什么不直接在模块顶层 useSessionStore()：Pinia 的 store 必须在 app 安装后才能实例化，
 * 顶层调用会在模块求值时炸掉；这里统一在 action 运行时取，既安全又只写一处。
 */
const sessionStore = () => useSessionStore()
const kbStore = () => useKbStore()

/** 未命中判定：知识库模式没有引用、或引用全是低分，都算没找到靠谱内容 */
const MISS_PATTERN = /未命中|没有找到足够相关的内容|no relevant/i

/** 判断是否属于「用户主动停止」：AbortError 在各浏览器上的 name/message 不一致，做多点兼容 */
function isAbortError(error) {
  if (!error) return false
  return error.name === 'AbortError' || error.code === 20 || /abort/i.test(String(error.message || ''))
}

/** 还没拿到服务端会话 ID 的「新会话」所用的桶键 */
const NEW_KEY = '__new__'
let draftSequence = 0
const nextDraftKey = () => `${NEW_KEY}:${++draftSequence}`

/** 会话 ID 可能是数字（接口）也可能是字符串（路由参数），统一成字符串键 */
function keyOf(id, draftKey = NEW_KEY) {
  return id == null || id === '' ? draftKey : String(id)
}

function ensureTrace(answer) {
  if (!answer.trace) {
    answer.trace = { requestId: '', route: '', routeReason: '', tools: [], phases: [], execution: null }
  }
  return answer.trace
}

/** 当前无桶时给视图用的只读空列表，避免 getter 返回 undefined */
const EMPTY_MESSAGES = Object.freeze([])

/**
 * 各会话正在进行的流的取消控制器（键与 conversations 的桶键一致）
 *
 * 刻意不放 state —— 放进响应式对象会被 Proxy 包住，abort() 内部槽会失效。
 * 每个会话一个控制器，是并行对话的前提：切走会话不再需要掐掉旧流，
 * 停止按钮也只中断「当前正在看的那一个」。
 */
const abortControllers = new Map()
/** 各会话正在运行中的流上下文（追踪权威 sessionId 与当前活跃助手气泡，供运行中实时引导使用） */
const activeRuns = new Map()

/** 最多在内存里保留多少个「已离开且空闲」的会话桶（LRU），切回已看过的会话 0ms 瞬开 */
const MAX_IDLE_BUCKETS = 20

/** 作用域标签并发请求锁，避免 AppLayout 与 ChatView 同时挂载时发两次 /api/kb/tags */
let scopeTagsPromise = null
let scopeTagsLoaded = false

/**
 * 对话流状态
 *
 * 为什么把「流式编排」放在 store 而不是视图里：
 *   - SSE 回调高频修改消息数组，放 store 后气泡组件能精确订阅到自己那一条，不必整棵树重渲染；
 *   - 停止 / 转智能问答 / 全库重搜 / 写回知识库 都要复用同一套「一问一流」逻辑；
 *   - 视图卸载不会丢掉半截回答（消息仍留在 store 里）。
 *
 * 为什么按会话分桶（conversations）而不是一份全局 messages/streaming：
 *   全局只有一份时，切会话要么串台、要么必须先掐掉旧流（旧版即如此，回来就看到「已中止」）。
 *   现在每个会话自带 { messages, streaming }，后台会话继续接收自己的流，
 *   视图通过 messages / streaming getter 只看到 activeSessionId 对应的那一桶。
 *   已访问的空闲桶按 LRU 保留最近 20 个，反复切换会话时无需重新拉接口和重解析 Markdown。
 */
const ROUTING_KEY = 'ray.chatRouting'

function initialRouting() {
  try {
    return localStorage.getItem(ROUTING_KEY) === 'agent' ? 'agent' : 'auto'
  } catch {
    return 'auto'
  }
}

export const useChatStore = defineStore('chat', {
  state: () => ({
    /** 按会话分桶：{ [sessionKey]: { messages: [], streaming: boolean, touchedAt: number } } */
    conversations: {},
    /** 当前模式：agent（智能问答） | kb（知识库问答） */
    mode: 'agent',
    /** 智能问答页内的处理方式；会话仍归属 AGENT，知识库页保持手动模式。 */
    agentRouting: initialRouting(),
    /** 知识库检索作用域标签，'ALL' 表示全库 */
    scopeTag: 'ALL',
    /** 可选作用域标签（优先来自 kb store 的 tags） */
    tags: [],
    /** 是否正在拉历史消息 */
    loadingHistory: false,
    /** 当前正在查看的会话 ID（可能还没同步到路由；null 表示新会话页） */
    activeSessionId: null,
    draftKey: nextDraftKey(),
    /** 建会话的并发锁，避免连点两次建出两个会话 */
    pendingSessions: {},
  }),

  getters: {
    /** 当前查看会话的消息列表（渲染用，含 citations / 状态标记） */
    messages: (state) => state.conversations[keyOf(state.activeSessionId, state.draftKey)]?.messages ?? EMPTY_MESSAGES,
    /** 当前查看的会话是否正在流式接收（别的会话在流不影响它，输入框互不锁死） */
    streaming: (state) => Boolean(state.conversations[keyOf(state.activeSessionId, state.draftKey)]?.streaming),
    isEmpty() {
      return this.messages.length === 0
    },
    /** 最后一条助手消息是否处于等待首个 token 的「思考」阶段 */
    thinking() {
      const last = this.messages[this.messages.length - 1]
      return Boolean(last && last.role === 'assistant' && last.streaming && !last.content)
    },
    /** 当前话题（写回知识库的标题、双出口迁移的问题） */
    lastQuestion() {
      for (let i = this.messages.length - 1; i >= 0; i -= 1) {
        if (this.messages[i].role === 'user') return this.messages[i].content
      }
      return ''
    },
  },

  actions: {
    async submitQuiz(message, blockId, optionId) {
      const sessionId = this.activeSessionId
      const mode = this.mode, requestMode = mode === 'agent' ? this.agentRouting : mode
      if (!sessionId || this.streaming || message.streaming || !/^\d+$/.test(String(message.id))) throw new Error('请等待回答保存完成后再提交')
      // Lock the conversation while saving so another send cannot race the follow-up.
      const bucket = this._bucket(keyOf(sessionId))
      bucket.streaming = true
      let result
      try {
        result = await api.post(`/sessions/${sessionId}/messages/${message.id}/quiz`, { blockId, optionId })
        message.content = result.content
      } finally { bucket.streaming = false }
      await this.send(result.prompt, { sessionId, mode, requestMode })
    },
    setAgentRouting(mode) {
      this.agentRouting = mode === 'agent' ? 'agent' : 'auto'
      try {
        localStorage.setItem(ROUTING_KEY, this.agentRouting)
      } catch {
        // 存储不可用时仍能在当前页面切换。
      }
    },

    setMode(mode) {
      this.mode = mode === 'kb' ? 'kb' : 'agent'
    },

    setScopeTag(tag) {
      this.scopeTag = tag || 'ALL'
    },

    /**
     * 拉取知识库标签作为检索作用域
     *
     * kb store 的 loadTags() 内部已经吞掉异常（标签失败不该挡住对话），
     * 但标签为空时再从会话列表里提取一次，保证作用域下拉在冷启动时也不是空的。
     */
    async loadScopeTags({ force = false } = {}) {
      if (!force && scopeTagsLoaded && this.tags.length) {
        return this.tags
      }
      if (scopeTagsPromise) return scopeTagsPromise

      scopeTagsPromise = (async () => {
        const kb = kbStore()
        if (force || !kb.tags.length) {
          await kb.loadTags()
        }
        if (Array.isArray(kb.tags) && kb.tags.length) {
          this.tags = kb.tags
          scopeTagsLoaded = true
          return this.tags
        }
        const session = sessionStore()
        try {
          if (!session.items.length && !session.loaded) await session.load()
          // 过滤掉单文档作用域哨兵串（"document:{id}"）——它不是用户可选的领域标签，
          // 放进来会变成一个能选中的作用域，选中后检索必然为空
          const tags = session.items
            .map((item) => item?.scopeTag)
            .filter((tag) => tag && tag !== 'ALL' && !String(tag).startsWith('document:'))
          this.tags = Array.from(new Set(tags)).map((tag) => ({ tag }))
          scopeTagsLoaded = true
        } catch {
          this.tags = []
        }
        return this.tags
      })()

      try {
        return await scopeTagsPromise
      } finally {
        scopeTagsPromise = null
      }
    },

    /** 拉取某个会话的历史消息（GET /api/sessions/{id}/messages） */
    async loadHistory(sessionId) {
      if (!sessionId) return []
      return api.get(`/sessions/${sessionId}/messages`, { params: { userId: useAuthStore().user?.userId } })
    },

    /**
     * 拉取单个会话的详情（GET /api/sessions/{id}）
     *
     * 历史消息接口只返回消息级字段，不带会话级的 scopeTag / applicationType。
     * 聊天页要判断"这是不是一条面试会话"（显示面试横幅），就必须单独取会话详情 ——
     * 单靠会话列表不行：直接打开 /kb/:id 或刷新页面时列表可能还没加载。
     * 取不到时返回 null，调用方按普通会话处理，不阻塞对话。
     */
    async loadSessionDetail(sessionId) {
      if (!sessionId) return null
      try {
        return await api.get(`/sessions/${sessionId}`, { params: { userId: useAuthStore().user?.userId } })
      } catch {
        return null
      }
    },

    /** 取（必要时新建）某个桶 key 对应的会话桶；返回的是响应式代理，可直接读写 */
    _bucket(key) {
      if (!this.conversations[key]) {
        this.conversations[key] = { messages: [], streaming: false, touchedAt: Date.now() }
      } else {
        this.conversations[key].touchedAt = Date.now()
      }
      return this.conversations[key]
    },

    /**
     * 回收空闲桶：
     * - force = true 时（例如 reset 清空 __new__ 桶），只要没在流式就立即删；
     * - 默认按 LRU 保留最近访问的 MAX_IDLE_BUCKETS 个非空会话桶，超出上限才淘汰最久未看的空闲桶，
     *   这样在多个会话之间来回点击时直接命中内存，0ms 瞬开、不闪骨架屏。
     */
    _pruneIfIdle(key, force = false) {
      const bucket = this.conversations[key]
      if (!bucket || bucket.streaming) return
      if (force || key.startsWith(NEW_KEY) || !bucket.messages.length) {
        delete this.conversations[key]
        return
      }
      const activeKey = keyOf(this.activeSessionId, this.draftKey)
      const idleKeys = Object.keys(this.conversations).filter((k) => {
        if (k === activeKey || k.startsWith(NEW_KEY)) return false
        const b = this.conversations[k]
        return b && !b.streaming
      })
      if (idleKeys.length <= MAX_IDLE_BUCKETS) return
      idleKeys.sort((a, b) => (this.conversations[a]?.touchedAt || 0) - (this.conversations[b]?.touchedAt || 0))
      const toEvict = idleKeys.slice(0, idleKeys.length - MAX_IDLE_BUCKETS)
      for (const k of toEvict) {
        delete this.conversations[k]
      }
    },

    /**
     * 把桶从旧 key 迁到新会话 ID（新会话拿到服务端 ID 时用）
     *
     * 为什么要迁而不是新建：流还在往旧桶里的那条助手气泡写，
     * 迁移保持同一个桶对象，send() 里捕获的引用和取消控制器都不会失效。
     * 只有用户此刻正看着这一桶时才改 activeSessionId（进而同步路由）——
     * 否则用户已经切去别的会话，不能被后台会话的 session 事件把视图拽回来。
     *
     * @returns {string} 迁移后的桶 key
     */
    _rebind(oldKey, newId) {
      const newKey = keyOf(newId)
      if (newKey === oldKey) return oldKey
      const bucket = this.conversations[oldKey]
      if (bucket) {
        bucket.touchedAt = Date.now()
        this.conversations[newKey] = bucket
        delete this.conversations[oldKey]
      }
      const controller = abortControllers.get(oldKey)
      if (controller) {
        abortControllers.set(newKey, controller)
        abortControllers.delete(oldKey)
      }
      const runState = activeRuns.get(oldKey)
      if (runState) {
        runState.sessionId = newId
        activeRuns.set(newKey, runState)
        activeRuns.delete(oldKey)
      }
      if (keyOf(this.activeSessionId, this.draftKey) === oldKey) this.activeSessionId = newId
      return newKey
    },

    /**
     * 切换当前查看的会话
     *
     * 只换「看哪一桶」，不碰任何正在进行的流；已访问过的会话桶按 LRU 留在内存中，
     * 超出上限时才淘汰最旧的空闲桶，兼顾秒开体验与内存占用。
     */
    activate(id) {
      const prevKey = keyOf(this.activeSessionId, this.draftKey)
      const nextKey = keyOf(id, this.draftKey)
      this.activeSessionId = id ?? null
      if (this.conversations[nextKey]) {
        this.conversations[nextKey].touchedAt = Date.now()
      }
      if (prevKey !== nextKey) this._pruneIfIdle(prevKey)
    },

    /** 该会话在内存里是否已有可直接展示的内容（正在流式 / 已缓存过历史 / 本地刚发过），有就不必重载历史 */
    hasLocalConversation(id) {
      const bucket = this.conversations[keyOf(id, this.draftKey)]
      return Boolean(bucket && (bucket.streaming || bucket.messages.length))
    },

    /** 清空对话（点「新会话」时用）：只回到新会话页，不再中断其它会话的流 */
    reset() {
      useUiStore().dismissWelcomeCards()
      const previousKey = keyOf(this.activeSessionId, this.draftKey)
      this.draftKey = nextDraftKey()
      this.activeSessionId = null
      this._pruneIfIdle(previousKey)
      // 作用域必须一起清：面试/精读会话的 scopeTag 是 "document:{id}"，
      // 不清的话下一条普通知识库会话会被建到同一个单文档作用域上（用户没要求却被锁死在一篇文档里）
      this.scopeTag = 'ALL'
    },

    /**
     * 历史消息 → 渲染用消息（citations 可能是 JSON 字符串，必须兼容解析）
     *
     * 目标会话正在流式时直接放弃：服务端落库的是半截回答，覆盖会把正在生成的气泡冲掉。
     *
     * @returns {boolean} 是否真的替换了
     */
    replaceHistory(rawMessages, sessionId = this.activeSessionId) {
      const bucket = this._bucket(keyOf(sessionId, this.draftKey))
      if (bucket.streaming) return false
      const list = Array.isArray(rawMessages) ? rawMessages : []
      bucket.messages = list.map((raw, index) => {
        const role = String(raw?.role || '').toLowerCase() === 'user' ? 'user' : 'assistant'
        const citations = parseCitations(raw?.citations)
        return {
          id: raw?.id ?? `history-${index}`,
          renderKey: raw?.id ?? `history-${index}`,
          role,
          content: raw?.content || '',
          attachments: parseAttachments(raw?.attachments),
          citations,
          loading: false,
          streaming: false,
          canceled: raw?.status === 'CANCELLED',
          error: '',
          miss:
            role === 'assistant' &&
            ((citations.length > 0 && isLowConfidence(citations)) ||
              MISS_PATTERN.test(markdownToPlainText(raw?.content || ''))),
          written: false,
          toolHint: '',
          question: '',
        }
      })
      return true
    },

    /** 导出当前会话消息（面试报告等场景需要全文） */
    exportMessages() {
      return this.messages.map((message) => ({
        role: message.role,
        content: message.content,
        citations: message.citations,
        status: message.error ? 'ERROR' : message.canceled ? 'CANCELLED' : 'DONE',
      }))
    },

    /** 往指定桶（缺省为当前查看的会话）追加一条消息，返回响应式的那条消息 */
    _push(message, key = keyOf(this.activeSessionId, this.draftKey)) {
      const messages = this._bucket(key).messages
      messages.push({
        id: message.id || `m-${Date.now()}-${messages.length}`,
        renderKey: message.id || `m-${Date.now()}-${messages.length}`,
        role: message.role,
        content: message.content || '',
        attachments: parseAttachments(message.attachments),
        citations: message.citations || [],
        loading: Boolean(message.loading),
        startedAt: message.startedAt ?? Date.now(),
        streaming: Boolean(message.streaming),
        steered: Boolean(message.steered),
        canceled: false,
        error: '',
        miss: false,
        written: false,
        toolHint: '',
        timings: message.timings ?? null,
        trace: message.trace ?? null,
        question: message.question || '',
      })
      return messages[messages.length - 1]
    },

    /** 系统提示（不进入对话流，比如「已新建xx会话」） */
    systemTip(text) {
      this._push({ role: 'system', content: text })
    },

    /**
     * 知识库模式需要「先建会话」
     *
     * 原因：检索作用域（scopeTag）只在建会话时可写，而 /api/chat/stream 的请求体里没有 scopeTag
     * （见 docs/API_CONTRACT.md 1.4）。智能问答不依赖作用域，交给后端在流开头回传 session_id 即可，
     * 这样也避免了「建了会话却一句话没发出去」留下空会话。
     *
     * 这里只负责建会话并返回 ID，不再改写 activeSessionId：
     * 建会话期间用户可能已切走，视图归属由 send() 通过 _rebind 判断。
     *
     * @param {string} question 提问内容（取前 30 字当标题）
     * @param {string|number|null} [sessionId] 本次发送归属的会话 ID，缺省取当前查看的会话
     * @returns {Promise<string|number|null>} 会话 ID；未就绪时返回 null（后端仍会兜底新建）
     */
    async ensureActiveSession(question, sessionId = this.activeSessionId, context = {}) {
      if (sessionId) return sessionId
      const mode = context.mode || this.mode
      if (mode !== 'kb') return null
      const key = context.key || keyOf(sessionId, this.draftKey)
      if (this.pendingSessions[key]) return this.pendingSessions[key]

      const pending = (async () => {
        const session = sessionStore()
        const created = await session.create({
          mode,
          title: String(question || '').slice(0, 30) || '新会话',
          scopeTag: context.scopeTag ?? this.scopeTag,
        })
        const id = created?.id ?? null
        return id
      })()
      this.pendingSessions[key] = pending

      try {
        return await pending
      } finally {
        if (this.pendingSessions[key] === pending) delete this.pendingSessions[key]
      }
    },

    /**
     * 移除一次失败的问答对（出错的回答 + 其用户问题），返回原问题供重试。
     * 回答气泡自带 question 字段（流式发送时写入）；历史加载的失败消息回退取前一条用户消息。
     */
    removePair(failedMessage) {
      const idx = this.messages.indexOf(failedMessage)
      if (idx === -1) return ''
      const failed = this.messages[idx]
      const question =
        failed.question ||
        (idx > 0 && this.messages[idx - 1].role === 'user' ? this.messages[idx - 1].content : '')
      const removeAt = [idx]
      if (idx > 0 && this.messages[idx - 1].role === 'user') removeAt.push(idx - 1)
      removeAt.sort((a, b) => b - a).forEach((i) => this.messages.splice(i, 1))
      return question
    },

    /**
     * 发送一问并接住流式回答
     *
     * 归属哪个会话由 options.sessionId（缺省取当前查看的会话）决定，发送期间用户切走不影响本次流：
     * 消息、streaming 标志、取消控制器都挂在这个会话自己的桶上。
     * 同一会话同一时刻只允许一个流（避免一问未答又追问把气泡顺序搅乱），不同会话互不阻塞。
     *
     * @param {string} text 提问内容
     * @param {{ sessionId?: string|number }} [options]
     * @returns {Promise<string>} 完整回答文本（供上层复用，如面试报告）
     */
    async send(text, options = {}) {
      const attachments = parseAttachments(options.attachments)
      const question = attachmentQuestion(text, attachments)
      if (!question) return ''

      const targetId = options.sessionId ?? this.activeSessionId
      let key = keyOf(targetId, this.draftKey)
      const bucket = this._bucket(key)
      if (bucket.streaming) return ''
      useUiStore().dismissWelcomeCards()

      // 模式在发送瞬间定格：流还在跑时用户可能切到另一个模式的路由，
      // 后续事件处理（miss 判定、侧边栏 mode 标记）必须按发起时的模式走
      const mode = options.mode || this.mode
      const requestMode = options.requestMode || (mode === 'agent' ? this.agentRouting : mode)

      if (!options.hiddenUserMessage) {
        this._push({ role: 'user', content: question, attachments }, key)
      }
      let activeAnswer = this._push({ role: 'assistant', loading: true, streaming: true, question, attachments }, key)
      bucket.streaming = true

      const controller = new AbortController()
      abortControllers.set(key, controller)
      let answerText = ''
      // 本次发送归属的会话 ID：send 进行期间用户可能切走会话（activeSessionId 被改写），
      // 收尾的 patch 必须打在发起本次对话的会话上，而不是切换后的会话上
      let sentSessionId = targetId ?? null
      const runState = {
        sessionId: sentSessionId,
        getAnswer: () => activeAnswer,
        sessionWaiters: [],
        resolveSession(id) {
          this.sessionId = id
          while (this.sessionWaiters.length) {
            const fn = this.sessionWaiters.shift()
            fn(id)
          }
        },
      }
      activeRuns.set(key, runState)

      try {
        const ensured = await this.ensureActiveSession(question, targetId, { key, mode, scopeTag: this.scopeTag })
        if (ensured) {
          sentSessionId = ensured
          runState.resolveSession(ensured)
          key = this._rebind(key, ensured)
        }

        await streamChat({
          message: question,
          mode: requestMode,
          sessionId: sentSessionId,
          userId: useAuthStore().user?.userId,
          fastReply: useUiStore().fastReply,
          attachmentIds: attachments.map(file => file.id),
          signal: controller.signal,
          onEvent: (event) => {
            if (event.type === 'steer-applied') {
              activeAnswer = this._applySteerEvent(event.payload, bucket, activeAnswer, key, question)
              return
            }
            this._handleEvent(event, activeAnswer, mode)
            // 后端回传权威 sessionId（首轮建会话 / 路由里的失效 ID 被纠正）时迁桶并同步归属
            if (event.type === 'session' && event.sessionId) {
              sentSessionId = event.sessionId
              runState.resolveSession(event.sessionId)
              key = this._rebind(key, event.sessionId)
            }
          },
        })
        answerText = activeAnswer.content
      } catch (error) {
        if (isAbortError(error)) {
          activeAnswer.canceled = true
        } else {
          const message = error?.message || '网络异常，请稍后重试'
          activeAnswer.error = message
          toast.error(message)
        }
      } finally {
        activeAnswer.loading = false
        activeAnswer.streaming = false
        bucket.streaming = false
        runState.resolveSession(sentSessionId)
        if (abortControllers.get(key) === controller) abortControllers.delete(key)
        if (activeRuns.get(key) === runState) activeRuns.delete(key)
        // 一个 token 都没收到就结束：给个占位，避免留下空气泡
        if (!activeAnswer.content && !activeAnswer.citations.length) {
          activeAnswer.content = activeAnswer.canceled ? '（已停止生成）' : activeAnswer.error ? '' : '（没有返回内容）'
        }
        // 标题沿用首问或服务端名称，后续提问只更新时间。
        // 桶已被 discard（会话中途被删）时不再 patch，否则会把已删除的会话 upsert 回列表
        if (sentSessionId && this.conversations[key] === bucket) {
          const current = sessionStore().items.find((item) => String(item.id) === String(sentSessionId))
          // 隐藏的开场提示（如面试 kickoff）不是用户问题，不能拿来当会话标题
          const firstQuestion = bucket.messages.find((item) => item.role === 'user')?.content
            || (options.hiddenUserMessage ? '' : question)
          const needsTitle = current && firstQuestion && (!current.title || current.title === '新会话')
          sessionStore().patch(sentSessionId, {
            ...(needsTitle ? { title: firstQuestion.slice(0, 30) } : {}),
            updatedAt: new Date().toISOString(),
          })
        }
      }

      return answerText
    },

    /**
     * 运行中实时引导：在当前会话仍在流式生成/调用工具时发送纠偏指令。
     * 若后端流恰好在提交瞬间已结束（accepted=false），自动等流收尾后无缝降级为普通发送，消息绝不丢失。
     */
    async steer(text, options = {}) {
      const message = String(text || '').trim()
      if (!message) return false
      const targetId = options.sessionId ?? this.activeSessionId
      const key = keyOf(targetId, this.draftKey)
      const bucket = this.conversations[key]
      if (!bucket?.streaming) {
        await this.send(message, options)
        return true
      }

      const runState = activeRuns.get(key)
      let sid = targetId ?? runState?.sessionId ?? this.activeSessionId
      if (!sid && runState) {
        sid = await new Promise((resolve) => {
          const timer = setTimeout(() => resolve(runState.sessionId || null), 1500)
          runState.sessionWaiters.push((id) => {
            clearTimeout(timer)
            resolve(id)
          })
        })
      }

      if (sid) {
        try {
          const res = await steerChat({ sessionId: String(sid), message })
          if (res?.accepted) {
            const liveAnswer = runState?.getAnswer?.()
            if (liveAnswer) {
              liveAnswer.toolHint = '已发送实时引导，正在调整回答方向…'
            }
            return true
          }
        } catch (error) {
          toast.error(error?.message || '发送引导失败')
          return false
        }
      }

      // 竞态兜底：后端流刚刚结束，短暂等待当前桶解锁后按普通消息发出
      const deadline = Date.now() + 2000
      while (bucket.streaming && Date.now() < deadline) {
        await new Promise((r) => setTimeout(r, 50))
      }
      if (!bucket.streaming) {
        await this.send(message, { ...options, sessionId: sid ?? targetId })
        return true
      }
      toast.warning('当前回答即将完成，请稍后再发送')
      return false
    },

    /** 处理后端回传的 steer_applied 事件：将引导消息插入对话流，并视情况拆分出新的实时助手气泡 */
    _applySteerEvent(payload, bucket, currentAnswer, key, fallbackQuestion) {
      const steerMessages = Array.isArray(payload?.steerMessages) ? payload.steerMessages : []
      const lastSteerText = steerMessages[steerMessages.length - 1]?.content || fallbackQuestion
      if (payload?.split) {
        if (payload.previousMessage?.id != null) currentAnswer.id = payload.previousMessage.id
        if (typeof payload.previousMessage?.content === 'string') currentAnswer.content = payload.previousMessage.content
        currentAnswer.loading = false
        currentAnswer.streaming = false
        currentAnswer.toolHint = ''
        for (const item of steerMessages) {
          this._push({ id: item?.id, role: 'user', content: item?.content || '', steered: true }, key)
        }
        const nextAnswer = this._push({ role: 'assistant', loading: true, streaming: true, question: lastSteerText }, key)
        nextAnswer.toolHint = '已收到你的引导，正在调整回答方向…'
        return nextAnswer
      }

      const idx = bucket.messages.indexOf(currentAnswer)
      const insertAt = idx >= 0 ? idx : bucket.messages.length
      const userEntries = steerMessages.map((item, offset) => ({
        id: item?.id || `steer-${Date.now()}-${offset}`,
        renderKey: item?.id || `steer-${Date.now()}-${offset}`,
        role: 'user',
        content: item?.content || '',
        attachments: [],
        citations: [],
        loading: false,
        startedAt: Date.now(),
        streaming: false,
        steered: true,
        canceled: false,
        error: '',
        miss: false,
        written: false,
        toolHint: '',
        timings: null,
        trace: null,
        question: '',
      }))
      bucket.messages.splice(insertAt, 0, ...userEntries)
      currentAnswer.toolHint = '已收到你的引导，正在调整回答方向…'
      return currentAnswer
    },

    /**
     * 处理单个 SSE 事件
     *
     * mode 是发起这次流时的模式，而不是此刻的全局模式：流在后台时用户可能已切到另一个模式的路由。
     */
    _handleEvent(event, answer, mode = this.mode) {
      switch (event.type) {
        case 'request': {
          ensureTrace(answer).requestId = event.requestId
          break
        }
        case 'status': {
          const labels = {
            queued: '请求已受理…', routing: '正在判断信息范围…', preparing: '正在准备对话上下文…',
            summarizing: '正在整理对话记忆，稍后继续…',
            generating: '正在等待模型响应…', thinking: '模型正在思考…', answering: '正在生成回答…',
            steering: '已收到你的引导，正在调整回答方向…',
            tool_preparing: '模型正在准备工具调用…', retrieving: '正在检索知识库…',
          }
          if (labels[event.status]) answer.toolHint = labels[event.status]
          const phases = ensureTrace(answer).phases
          if (event.status && phases[phases.length - 1] !== event.status) {
            phases.push(event.status)
          }
          break
        }
        case 'execution': {
          ensureTrace(answer).execution = event.execution || null
          break
        }
        case 'metrics': {
          answer.timings = event.metrics
          break
        }
        case 'message': {
          answer.id = event.message.id
          answer.content = event.message.content
          answer.loading = false
          break
        }
        case 'route': {
          const labels = { DIRECT: '正在组织回答…', AUTO: '正在准备回答…', AGENT: '正在准备工具问答…', KNOWLEDGE: '正在查询知识库…', CLARIFY: '需要确认信息范围' }
          answer.toolHint = labels[event.route] || ''
          const trace = ensureTrace(answer)
          trace.route = event.route
          if (event.reason) trace.routeReason = event.reason
          break
        }
        case 'delta': {
          // 全量累积在消息对象上：气泡只订阅自己那一条，流式期间不必重渲染整棵树
          answer.content += event.content || ''
          answer.loading = false
          answer.canceled = false
          break
        }
        case 'session': {
          // 后端回传权威 sessionId（路由里可能带着失效 ID，或首轮建会话时为空）。
          // 桶迁移与是否改写当前视图由 send() 的 _rebind 负责，这里只补侧边栏条目。
          // 必须带上 mode：patch 对未知会话是 upsert，缺 mode 会让这条会话
          // 在侧边栏的模式过滤里对不上号（知识库会话跑到智能问答列表或干脆消失）
          sessionStore().patch(event.sessionId, { mode })
          break
        }
        case 'tool': {
          const toolLabels = {
            web_search: '正在联网检索网页与图片…',
            web_fetch: '正在读取网页正文…',
            kb_search: '正在检索知识库原文…',
            wiki_browse: '正在查阅自进化 Wiki…',
          }
          answer.toolHint = toolLabels[event.name] || `正在调用工具：${event.name}`
          ensureTrace(answer).tools.push(event.name)
          break
        }
        case 'miss': {
          // 服务端明确判定「检索未命中」（没调模型，或探测窗口拦截拒答走双出口）。
          // 同步清空可能存在的残余引用，避免未命中引导卡片下方挂着无关片段。
          answer.miss = true
          answer.citations = []
          break
        }
        case 'citations': {
          // 合并留到渲染时做（这里保留原始列表，便于判断是否「未命中」）
          answer.citations = Array.isArray(event.citations) ? event.citations : []
          // 只补判不改判：未命中时服务端下发的低分卡片可能混入关键词召回的结果，
          // 其相似度会被算成高分，纯靠相似度会误判成"命中了"，所以已置位的 miss 必须保留。
          answer.miss = answer.miss || isLowConfidence(event.citations)
          break
        }
        case 'done': {
          answer.done = true
          if (mode === 'kb' && !answer.citations.length) {
            answer.miss = MISS_PATTERN.test(markdownToPlainText(answer.content))
          }
          break
        }
        case 'error': {
          answer.error = event.message || '生成失败'
          toast.error(answer.error)
          break
        }
        default:
          break
      }
    },

    /**
     * 用户点「停止」：中断指定会话（缺省为当前查看的会话）的 fetch，
     * 后端会把半截回答标 CANCELLED 落库。其它会话的流不受影响。
     */
    stop(sessionId = this.activeSessionId) {
      const key = keyOf(sessionId, this.draftKey)
      const controller = abortControllers.get(key)
      if (controller) {
        controller.abort()
        abortControllers.delete(key)
      }
    },

    /**
     * 会话被删除：中断它的流并丢弃本地桶
     *
     * 切会话不再中断流之后，删除就成了唯一「必须掐流」的场景——
     * 否则后台流收尾时会把已删除的会话重新 patch 回侧边栏。
     */
    discard(sessionId) {
      this.stop(sessionId)
      delete this.conversations[keyOf(sessionId, this.draftKey)]
    },

    /** 是否要走「未命中双出口」 */
    isMiss(message) {
      if (!message || message.role !== 'assistant' || message.streaming) return false
      if (message.citations?.length) return Boolean(message.miss)
      return MISS_PATTERN.test(markdownToPlainText(message.content))
    },

    /**
     * 未命中双出口：全库再搜一次
     *
     * 后端新建「作用域=ALL 的知识库会话」并只迁移当前问题，
     * 返回新 sessionId 后由视图带着它重新发流。
     */
    async retryFullLibrary(question) {
      const target = String(question || this.lastQuestion || '').trim()
      if (!target) return null
      const data = await this._transfer(
        () => chatTransferApi.retryFullLibrary({ question: target }),
        '已新建全库检索会话，仅迁移当前问题。',
      )
      if (!data) return null
      this.setMode('kb')
      this.setScopeTag('ALL')
      return data
    },

    /** 未命中双出口：转智能问答 */
    async transferToAgent(question) {
      const target = String(question || this.lastQuestion || '').trim()
      if (!target) return null
      const data = await this._transfer(
        () => chatTransferApi.transferToAgent({ question: target, scopeTag: this.scopeTag }),
        '已新建智能问答会话，仅迁移当前问题。',
      )
      if (!data) return null
      this.setMode('agent')
      return data
    },

    async _transfer(request, tipText) {
      try {
        const data = await request()
        const sessionId = data?.sessionId
        if (sessionId) {
          const newKey = keyOf(sessionId)
          this.conversations[newKey] = { messages: [], streaming: false, touchedAt: Date.now() }
          if (tipText) {
            this._push({ role: 'system', content: tipText }, newKey)
          }
          sessionStore().patch(sessionId, {
            mode: data?.mode ? String(data.mode).toLowerCase() : this.mode,
            scopeTag: data?.scopeTag ?? null,
            title: data?.question ? String(data.question).slice(0, 30) : '新会话',
          })
        }
        return { sessionId, question: data?.question || '' }
      } catch (error) {
        toast.error(error?.message || '切换失败，请稍后重试')
        return null
      }
    },

    /**
     * 智能问答结果写回知识库（F-52）
     *
     * 只走 NEW 模式：APPEND 需要已有 documentId，对话页没有这个上下文。
     */
    async writeToKnowledgeBase({ mode = 'NEW', title, tag, documentId, content }) {
      try {
        const data = await knowledgeWriteApi.write({
          userId: useAuthStore().user?.userId,
          mode,
          title: title || '未命名笔记',
          tag: tag && tag !== 'ALL' ? tag : null,
          documentId: documentId ?? null,
          content,
        })
        toast.success(
          data?.mode === 'APPEND'
            ? `已追加到指定文档（${data?.chunkCount ?? 0} 个新片段）`
            : `已新建知识库文档（${data?.chunkCount ?? 0} 个片段）`,
        )
        // 新文档带标签时标签体系会变，刷新一下作用域下拉（kb store 内部已吞异常）
        this.loadScopeTags({ force: true })
        return data
      } catch (error) {
        toast.error(error?.message || '写入知识库失败')
        return null
      }
    },

    /**
     * 引用卡片点击 → 打开知识库并高亮命中片段
     *
     * 只调用契约里的 openChunk(documentId, chunkId, hitText)，真正的分片加载由 kb 视图负责，
     * 路由跳转也交给视图，这样对话模块不依赖知识库模块的内部实现。
     */
    async openCitation(citation) {
      if (citation?.documentId == null && citation?.url) {
        window.open(citation.url, '_blank', 'noopener,noreferrer')
        return true
      }
      if (citation?.documentId == null) {
        toast.warning('该引用缺少文档 ID，无法定位原文')
        return false
      }
      // 文档列表可能还没加载过，先补一次，kb store 才能解析出文档标题
      const kb = kbStore()
      if (!kb.docs.some((doc) => String(doc.id) === String(citation.documentId))) {
        try {
          await kb.loadDocs({ page: 1, size: 50, keyword: '' })
        } catch {
          /* 列表加载失败不影响定位，标题会退回「文档 #id」 */
        }
      }
      kb.openChunk(citation.documentId, citation.chunkId, citation.content)
      return true
    },
  },
})
