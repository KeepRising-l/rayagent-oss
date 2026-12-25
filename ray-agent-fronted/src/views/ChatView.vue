<script setup>
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'

import ChatComposer from '@/components/chat/ChatComposer.vue'
import DragUploadMask from '@/components/chat/DragUploadMask.vue'
import RayButton from '@/components/ui/RayButton.vue'
import RayIcon from '@/components/ui/RayIcon.vue'
import KbWriteDialog from '@/components/chat/KbWriteDialog.vue'
import { readableContent } from '@/utils/contentBlocks'
import MessageList from '@/components/chat/MessageList.vue'
import { toast } from '@/composables/useToast'
import { buildKickoffPrompt, normalizeInterviewHistory } from '@/api/interview'
import { useChatStore } from '@/stores/chat'
import { useInterviewStore } from '@/stores/interview'
import { useLlmStore } from '@/stores/llm'
import { useSessionStore } from '@/stores/session'
import { useKbStore } from '@/stores/kb'
import { useUiStore } from '@/stores/ui'
import { attachmentApi } from '@/api/attachments'
import { attachmentError, createUploadDraftId, MAX_ATTACHMENTS } from '@/utils/attachments'

/**
 * 对话页（/chat/:sessionId? 智能问答、/kb/:sessionId? 知识库问答共用同一个组件）
 *
 * 职责边界：
 *   - 视图只做「渲染 + 交互 + 路由」三件事；
 *   - SSE 编排、消息列表、引用合并等有状态逻辑都在 chat store 与 components/chat/ 里；
 *   - 模式不再由页面内的分段控件决定：右上角的全局模式按钮只切路由，
 *     路由 meta.chatMode 是 store 模式的唯一来源（模式与路由一一对应）。
 * 这样路由切换（sessionId 变化）时只要换一次数据源，不会把流式状态搅乱。
 */
const route = useRoute()
const router = useRouter()
const chat = useChatStore()
const session = useSessionStore()
const kb = useKbStore()
const ui = useUiStore()
const llm = useLlmStore()
const interview = useInterviewStore()

/* ── 面试会话态 ──
 * 模拟面试不是独立模式，而是「作用域=单篇文档 + applicationType=interview」的知识库会话。
 * 所以在聊天页靠会话详情里的 applicationType 判断当前是不是在面试，
 * 而不是靠路由或全局模式。 */
const isInterview = ref(false)
const interviewTitle = ref('')
const finishingInterview = ref(false)
/** 按会话找回的面试记录：用来区分「进行中」（能结束出报告）和「已完成」（只能看报告） */
const interviewRecord = ref(null)
/** 已触发过开场的会话 ID，避免刷新/重进时重复发开场消息 */
const kickoffSentFor = ref(null)

/** 面试已结束：横幅主操作从「结束并生成报告」换成「查看面试报告」 */
const interviewDone = computed(
  () => String(interviewRecord.value?.status || '').toUpperCase() === 'COMPLETED',
)

const interviewNow = ref(Date.now())
let interviewTimer = null

const interviewRound = computed(() =>
  Math.max(1, chat.messages.filter((m) => m.role === 'assistant').length),
)
const interviewAnsweredCount = computed(() =>
  chat.messages.filter((m) => m.role === 'user' && m.content !== '请开始面试。').length,
)
const interviewDurationText = computed(() => {
  const startRaw = interviewRecord.value?.createdAt
  const startMs = startRaw ? Date.parse(startRaw) : NaN
  if (!Number.isFinite(startMs)) return ''
  const endRaw = interviewDone.value ? interviewRecord.value?.finishedAt : null
  const endMs = endRaw && Number.isFinite(Date.parse(endRaw)) ? Date.parse(endRaw) : interviewNow.value
  const diffSec = Math.max(0, Math.floor((endMs - startMs) / 1000))
  const mm = String(Math.floor(diffSec / 60)).padStart(2, '0')
  const ss = String(diffSec % 60).padStart(2, '0')
  return `${mm}:${ss}`
})

/** 输入草稿按会话缓存（评审 P0：切会话不再丢草稿，防串台语义保留——每个会话只看到自己的 draft） */
const drafts = reactive({})
const attachmentDrafts = reactive({})
const attachmentUploads = new Map()
const attachmentKey = computed(() => `${route.name}:${sessionId.value || chat.draftKey}`)
const attachments = computed(() => attachmentDrafts[attachmentKey.value] || [])
const attachmentsBusy = computed(() => attachments.value.some(file => file.status === 'uploading' || file.status === 'error'))

async function onFiles(files) {
  if (chat.streaming) return
  const key = attachmentKey.value
  const list = attachmentDrafts[key] ||= []
  for (const file of files) {
    if (list.length >= MAX_ATTACHMENTS) { toast.warning('每条消息最多5个附件'); break }
    const error = attachmentError(file)
    if (error) { toast.error(`${file.name}：${error}`); continue }
    const id = createUploadDraftId()
    const item = reactive({ id, name: file.name, size: file.size, mediaType: file.type, status: 'uploading', error: '' })
    const controller = new AbortController()
    list.push(item)
    attachmentUploads.set(id, controller)
    // 不阻塞其它选择；每个结果只写回它所属的草稿，切会话不会串附件。
    attachmentApi.upload(file, controller.signal).then(info => {
      if (list.includes(item)) Object.assign(item, info, { status: 'ready' })
    }).catch(error => {
      if (list.includes(item) && !controller.signal.aborted) Object.assign(item, { status: 'error', error: error.message || '上传失败，请移除后重试' })
    }).finally(() => attachmentUploads.delete(id))
  }
}

function removeAttachment(id) {
  attachmentUploads.get(id)?.abort()
  const list = attachmentDrafts[attachmentKey.value]
  const index = list?.findIndex(file => file.id === id)
  if (index >= 0) list.splice(index, 1)
}
onBeforeUnmount(() => { attachmentUploads.forEach(controller => controller.abort()); attachmentUploads.clear() })
const draft = computed({
  get: () => drafts[sessionId.value || chat.draftKey] ?? '',
  set: (value) => {
    drafts[sessionId.value || chat.draftKey] = value
  },
})
const transferring = ref(false)
const writing = ref(false)
const writeTarget = ref(null)
const resolvingRoute = ref(false)
/** 延迟展示骨架屏：本地历史接口通常 15~30ms 返回，满屏闪一帧骨架反而显得卡顿；超过 120ms 才显示骨架 */
const showLoadingSkeleton = ref(false)
let skeletonTimer = null

watch(
  () => chat.loadingHistory || resolvingRoute.value,
  (busy) => {
    clearTimeout(skeletonTimer)
    if (!busy) {
      showLoadingSkeleton.value = false
      return
    }
    skeletonTimer = setTimeout(() => {
      if (chat.loadingHistory || resolvingRoute.value) {
        showLoadingSkeleton.value = true
      }
    }, 120)
  },
  { immediate: true },
)

const composerRef = ref(null)

const sessionId = computed(() => {
  const raw = route.params.sessionId
  return typeof raw === 'string' && raw ? raw : null
})

/** 写回知识库时的默认标题：优先当前问题，其次回答首行 */
const writeDefaultTitle = computed(() => {
  const question = writeTarget.value?.question || chat.lastQuestion || ''
  if (question) return question.slice(0, 40)
  return String(writeTarget.value?.content || '').split('\n')[0].slice(0, 40)
})

/**
 * 写回知识库对话框的默认标签
 *
 * 单文档作用域（"document:{id}"）是内部哨兵串，不是用户标签 ——
 * 直接透出去会把 "document:5" 预填成标签，甚至可能被当成标签写进 document.tag。
 */
const writeDefaultTag = computed(() => {
  const scope = String(chat.scopeTag || '')
  return scope.startsWith('document:') ? '' : chat.scopeTag
})

/* ── 模式：完全由路由 meta 驱动 ── */

/**
 * 把路由上的模式同步进 store
 *
 * 缺省按 agent：meta 还没配好（或未来新增其它对话路由忘配）时，
 * store 里也必须是一个已知值，否则下游 send/Composer 会拿到 undefined。
 */
function syncModeFromRoute() {
  chat.setMode(route.meta?.chatMode || 'agent')
}

onMounted(async () => {
  // 挂载时先对齐模式：直接进 /kb 或在两个模式间跳转时，store 里可能还留着上一次的值
  syncModeFromRoute()
  // 并行预热：不再串行 await 阻塞页面渲染与输入框聚焦；已加载过则直接复用内存状态
  chat.loadScopeTags()
  await llm.ensureLoaded()
  if (llm.configured) composerRef.value?.focus()
})

/**
 * 右上角全局模式按钮只切路由，而 /chat 与 /kb 可能被复用同一个组件实例（不会重新 onMounted），
 * 所以必须额外盯住 meta.chatMode；少了这个 watch，store 的模式会停在切换前的旧值上。
 */
watch(() => route.meta?.chatMode, syncModeFromRoute)

/* ── 会话 store：加载历史消息 / 作用域 ── */

/**
 * 路由切换序号：每次 sessionId 变化 +1。
 * 切会话不再中断旧流后，旧会话的历史加载/开场流可能比新会话更晚结束，
 * loading 标志的收尾必须认序号，否则旧请求会把新会话的加载态提前关掉（或永远关不掉）。
 */
let routeSeq = 0

/**
 * 加载历史消息
 *
 * citations 字段后端存的是 JSON 字符串（见 SessionController.msgDto），
 * 统一交给 chat store 的 replaceHistory 解析，视图不碰原始字段。
 *
 * 注意历史里虽然带着会话自身的 mode，但这里刻意不再回写 chat.setMode：
 * 模式已经由路由 meta 决定，若让历史数据反向覆盖，就会出现「地址栏是 /chat 但按 kb 管线发问」的错位。
 *
 * keepMessages：会话已在内存里（后台还在流式，或已缓存过历史）时为 true——
 * 消息以内存为准（服务端落库的可能只是半截回答），只刷新会话级状态（作用域 / 面试态）。
 */
async function loadHistory(id, { keepMessages = false } = {}) {
  const seq = routeSeq
  if (!keepMessages) chat.loadingHistory = true
  let needKickoff = false
  try {
    // 优先从侧边栏已加载的 session.items 里取会话元数据（scopeTag / applicationType / title），
    // 仅在直链进入或刷新导致列表未命中时才单独请求 /api/sessions/{id}，少打一半接口
    const cachedDetail = session.items.find((item) => String(item.id) === String(id)) || null
    const [list, fetchedDetail] = await Promise.all([
      keepMessages ? null : chat.loadHistory(id),
      cachedDetail ? null : chat.loadSessionDetail(id),
    ])
    const detail = cachedDetail || fetchedDetail
    if (String(sessionId.value) !== String(id)) return
    // 作用域仍然跟随会话本身：用户可能直接粘贴 URL 进来，发送时要带上这条会话真实的作用域
    if (detail?.scopeTag) chat.setScopeTag(detail.scopeTag)
    await applySessionDetail(detail)
    if (list) {
      chat.replaceHistory(isInterview.value ? normalizeInterviewHistory(list) : list, id)
    }
    // 面试会话首次进入（还没有任何消息）时由前端触发开场，让面试官问出第一题
    needKickoff =
      !keepMessages &&
      isInterview.value &&
      Array.isArray(list) &&
      list.length === 0 &&
      kickoffSentFor.value !== String(id) &&
      String(sessionId.value) === String(id)
    if (needKickoff) kickoffSentFor.value = String(id)
  } catch (error) {
    // 404 说明会话不存在（比如被删了）：提示后切回新会话，避免页面停在空白
    toast.error(error?.message || '加载历史消息失败')
    if (error?.code === 404) router.replace({ name: route.name || 'chat' })
  } finally {
    if (!keepMessages && seq === routeSeq) chat.loadingHistory = false
  }
  // 开场流放到 loading 收尾之后且不 await：流可能持续很久，
  // 挂在加载窗口里会让会话一直显示「加载中」，切到别的会话后也不会结束
  if (needKickoff) chat.send(buildKickoffPrompt(), { sessionId: id, hiddenUserMessage: true })
}

/**
 * 应用会话详情：判断是否面试会话，并让面试 store 认出当前会话
 *
 * 「结束并生成报告」要调 POST /interviews/{id}/complete，需要面试记录 id；
 * 而直链进入 /kb/:id 时面试 store 的 current 是空的，所以按 sessionId 反查一次。
 */
async function applySessionDetail(detail) {
  isInterview.value = String(detail?.applicationType || '').toLowerCase() === 'interview'
  interviewTitle.value = detail?.title || ''
  interviewRecord.value = null
  if (isInterview.value && detail?.id != null) {
    interviewRecord.value = await interview.restoreBySessionId(detail.id)
  }
}

/** 打开这场面试的报告（面试会话本身就是 kb 会话，报告按面试记录 id 取） */
function openInterviewReport() {
  const id = interviewRecord.value?.id
  if (id == null) {
    toast.error('没找到这场面试的报告，可能记录还未生成')
    return
  }
  router.push({ name: 'interview-report', params: { id } })
}

/** 结束面试：模型写报告 → 落库 → 跳报告页 */
async function onFinishInterview() {
  if (finishingInterview.value || chat.streaming) return
  finishingInterview.value = true
  try {
    const result = await interview.finishAndReport()
    if (result.ok) {
      toast.success('面试已结束，报告已生成')
      // 把记录状态同步回本地：横幅据此从「结束并生成报告」切成「查看面试报告」
      interviewRecord.value = result.data
      router.push({ name: 'interview-report', params: { id: result.data.id } })
    } else {
      toast.error(result.error || '结束面试失败')
    }
  } finally {
    finishingInterview.value = false
  }
}

watch(
  sessionId,
  async (id) => {
    const seq = (routeSeq += 1)
    if (!id) {
      // 已经跑到「新会话」但 store 里还留着旧会话时清空，否则模式按钮切过来看不出效果
      // （reset 只回到新会话页，不会中断其它会话仍在跑的流）
      if (chat.activeSessionId) chat.reset()
      chat.loadingHistory = false
      resolvingRoute.value = false
      // 面试态是随会话走的，换到新会话必须复位，否则会挂着上一场的横幅
      isInterview.value = false
      interviewTitle.value = ''
      interviewRecord.value = null
      return
    }
    // 切会话只换「看哪一桶」，不再终止旧会话的流：每个会话的消息 / streaming / 取消控制器
    // 都挂在 chat store 里它自己的桶上，旧流在后台继续写自己的气泡，切回来就能看到完整回答。
    // 旧版在这里调 chat.stop()，所以切走再回来只会看到「对话已被中止」。
    chat.activate(id)
    // 让侧边栏的高亮与 URL 对齐（store 的 setCurrent 由 session 模块提供）
    session.setCurrent?.(id)
    if (chat.hasLocalConversation(id)) {
      // 内存里已有（后台正在流 / 已缓存过历史 / 本地刚发出）：消息以内存为准，0ms 瞬开
      chat.loadingHistory = false
      resolvingRoute.value = false
      await loadHistory(id, { keepMessages: true })
      return
    }
    resolvingRoute.value = true
    await loadHistory(id)
    if (seq === routeSeq) resolvingRoute.value = false
  },
  { immediate: true },
)

/**
 * 会话 ID 一确定就同步进路由（不产生历史记录）
 *
 * 三个要点：
 *  1. 必须在这里 watch 而不是等 send() 结束再 replace —— 否则用户在流式过程中点了引用卡片，
 *     流一结束就会被 replace 拽回对话页（真实踩到过的竞态）；
 *  2. 目标用「当前路由自己的名字」（chat / kb）：模式与路由一一对应，
 *     智能问答的首轮建会话要落在 /chat/xxx，知识库的要落在 /kb/xxx；
 *  3. 只在当前路由确实带 meta.chatMode（即还停在某个对话路由）时同步，
 *     用户已经跳到设置页/管理端时不抢路由。
 */
watch(
  () => chat.activeSessionId,
  (id) => {
    if (!id || !route.meta?.chatMode || !route.name) return
    if (String(id) === String(sessionId.value)) return
    router.replace({ name: route.name, params: { sessionId: String(id) } })
  },
)

/* ── 发送 / 停止 ── */

async function onSend(text, retryAttachments) {
  if (chat.streaming) return
  if (attachmentsBusy.value && !retryAttachments) { toast.warning('请等待附件上传完成，或移除失败的附件'); return }
  const files = retryAttachments || attachments.value.map(({ id, name, mediaType, size }) => ({ id, name, mediaType, size }))
  const targetId = sessionId.value
  const key = attachmentKey.value
  draft.value = ''
  attachmentDrafts[key] = []
  await chat.send(text, { sessionId: targetId, attachments: files })
  composerRef.value?.focus()
}

function onStop() {
  chat.stop()
}

async function onSteer(text) {
  const clean = String(text || '').trim()
  if (!clean) return
  const targetId = sessionId.value
  draft.value = ''
  await chat.steer(clean, { sessionId: targetId })
  composerRef.value?.focus()
}

/** 重试失败的回答：移除失败的问答对，用原问题重新发送 */
function onRetryMessage(message) {
  if (chat.streaming) return
  const question = chat.removePair(message)
  if (!question) return
  onSend(question, message.attachments || [])
}

function onQuickSend(text) {
  if (chat.streaming) return
  onSend(text)
}

/* ── 引用卡片 → 知识库定位高亮 ── */

/**
 * 引用卡片 → 知识库定位高亮
 *
 * 定位信息由 chat.openCitation 写进 kb store（内部已调用 openChunk(documentId, chunkId, hitText)），
 * 分片抽屉改由全局（AppLayout）承载：这一层既不再跳页、也不再开关抽屉，
 * 于是用户一边流式接收回答一边点引用，不会被从对话里拽走，也不会把正在跑的流打断。
 */
async function onOpenCitation(citation) {
  await chat.openCitation(citation)
}

/* ── 未命中双出口 ── */

async function onRetryFull() {
  if (transferring.value || chat.streaming) return
  transferring.value = true
  try {
    const result = await chat.retryFullLibrary()
    if (!result) return
    if (result.sessionId) {
      await router.replace({ name: 'kb', params: { sessionId: String(result.sessionId) } })
    }
    if (result.question) await chat.send(result.question, { sessionId: result.sessionId, mode: 'kb', requestMode: 'kb' })
  } finally {
    transferring.value = false
  }
}

async function onTransferAgent() {
  if (transferring.value || chat.streaming) return
  transferring.value = true
  try {
    const result = await chat.transferToAgent()
    if (!result) return
    if (result.sessionId) {
      await router.replace({ name: 'chat', params: { sessionId: String(result.sessionId) } })
    }
    if (result.question) await chat.send(result.question, { sessionId: result.sessionId, mode: 'agent' })
  } finally {
    transferring.value = false
  }
}

/* ── 写回知识库 ── */

async function onWriteKb(message) {
  if (!message?.content) return
  // 后端列表接口 size 上限 50，拉起 100 会被 400 拒绝、文档列表为空，
  // 「追加到已有文档」入口就只剩新建。这里对齐上限并清空筛选 keyword，避免沿用检索关键词。
  await kb.loadDocs({ page: 1, size: 50, keyword: '' }).catch(() => {})
  writeTarget.value = message
}

async function confirmWrite({ mode, title, tag, documentId, content }) {
  writing.value = true
  try {
    const result = await chat.writeToKnowledgeBase({ mode, title, tag, documentId, content })
    if (result && writeTarget.value) writeTarget.value.written = true
    if (result) writeTarget.value = null
  } finally {
    writing.value = false
  }
}

/* ── 全屏拖拽上传（知识库模式默认入库，智能问答模式默认作对话附件） ── */
const draggingFiles = ref(false)
const draggedFileCount = ref(0)
let dragDepth = 0

function hasDraggedFiles(event) {
  return Array.from(event.dataTransfer?.types || []).includes('Files')
}

function countDraggedFiles(event) {
  const items = Array.from(event.dataTransfer?.items || [])
  const fileItems = items.filter((item) => item.kind === 'file')
  return fileItems.length || event.dataTransfer?.files?.length || 0
}

function resetDragState() {
  dragDepth = 0
  draggingFiles.value = false
  draggedFileCount.value = 0
}

function onDragEnter(event) {
  if (!hasDraggedFiles(event)) return
  dragDepth += 1
  draggingFiles.value = true
  const count = countDraggedFiles(event)
  if (count > 0) draggedFileCount.value = count
}

function onDragLeave(event) {
  if (!hasDraggedFiles(event)) return
  dragDepth -= 1
  if (dragDepth <= 0) {
    resetDragState()
  }
}

function onDragOver(event) {
  if (!hasDraggedFiles(event)) return
  event.preventDefault()
  if (event.dataTransfer) {
    event.dataTransfer.dropEffect = 'copy'
  }
}

async function onDrop(event) {
  if (!hasDraggedFiles(event)) return
  event.preventDefault()
  resetDragState()
  const files = Array.from(event.dataTransfer?.files || [])
  if (!files.length) return

  if (chat.mode === 'kb') {
    const rawScope = String(chat.scopeTag || '')
    const tag = rawScope && rawScope !== 'ALL' && !rawScope.startsWith('document:') ? rawScope : ''
    ui.setKbSidebarTab('docs')
    await kb.uploadFiles(files, { tag })
    chat.loadScopeTags()
    return
  }

  await onFiles(files)
}

onMounted(() => {
  interviewTimer = setInterval(() => {
    if (isInterview.value && !interviewDone.value) {
      interviewNow.value = Date.now()
    }
  }, 1000)
  document.addEventListener('dragenter', onDragEnter)
  document.addEventListener('dragleave', onDragLeave)
  document.addEventListener('dragover', onDragOver)
  document.addEventListener('drop', onDrop)
  window.addEventListener('blur', resetDragState)
})

onBeforeUnmount(() => {
  clearTimeout(skeletonTimer)
  clearInterval(interviewTimer)
  document.removeEventListener('dragenter', onDragEnter)
  document.removeEventListener('dragleave', onDragLeave)
  document.removeEventListener('dragover', onDragOver)
  document.removeEventListener('drop', onDrop)
  window.removeEventListener('blur', resetDragState)
})
</script>

<template>
  <div class="chat-view">
    <!--
      这一层刻意不再有页面级顶栏：
      模式切换归右上角全局按钮（切路由）、作用域归全局顶栏、停止按钮 ChatComposer 里已有。
      整行高度还回消息区，界面也更干净。
    -->

    <!-- 面试横幅：面试是知识库会话的一个应用场景。进行中可结束出报告；已结束则给报告入口 -->
    <div v-if="isInterview" class="interview-banner glass">
      <RayIcon name="graduation" :size="18" />
      <div class="interview-banner-text">
        <strong>模拟面试</strong>
        <span>{{ interviewTitle || '面试素材' }}</span>
        <span class="interview-progress">
          第 {{ interviewRound }} 题 · 已答 {{ interviewAnsweredCount }} 轮<template v-if="interviewDurationText"> · {{ interviewDurationText }}</template>
        </span>
      </div>
      <RayButton v-if="interviewDone" variant="ghost" @click="openInterviewReport">
        查看面试报告
      </RayButton>
      <RayButton
        v-else
        variant="primary"
        :disabled="finishingInterview || chat.streaming"
        @click="onFinishInterview"
      >
        {{ finishingInterview ? '正在生成报告…' : '结束并生成报告' }}
      </RayButton>
    </div>

    <MessageList
      :messages="chat.messages"
      :conversation-key="`${chat.mode}:${chat.activeSessionId || chat.draftKey}`"
      :loading="showLoadingSkeleton"
      :transferring="transferring"
      :writing="writing"
      :mode="chat.mode"
      :retrying="chat.streaming"
      @retry="onRetryMessage"
      @open-citation="onOpenCitation"
      @retry-full="onRetryFull"
      @transfer-agent="onTransferAgent"
      @write-kb="onWriteKb"
      @quick-send="onQuickSend"
    />

    <!-- BYOK 硬门槛：未配置模型服务时，输入区替换为引导面板 -->
    <div v-if="llm.configured === false" class="llm-gate glass">
      <RayIcon name="shield" :size="20" />
      <div class="llm-gate-text">
        <strong>还没有配置模型服务</strong>
        <span>每个账号需要配置自己的 API URL 与 Key 才能开始提问。你的 Key 只保存在你的账号下。</span>
      </div>
      <RayButton variant="primary" @click="router.push('/settings')">去设置</RayButton>
    </div>
    <ChatComposer
      v-if="llm.configured !== false"
      ref="composerRef"
      v-model="draft"
      :streaming="chat.streaming"
      :mode="chat.mode"
      :scope-tag="chat.scopeTag"
      :attachments="attachments"
      :attachments-busy="attachmentsBusy"
      :interview="isInterview && !interviewDone"
      @files="onFiles"
      @remove-attachment="removeAttachment"
      @send="onSend"
      @steer="onSteer"
      @stop="onStop"
    />

    <KbWriteDialog
      v-if="writeTarget"
      :default-title="writeDefaultTitle"
      :default-tag="writeDefaultTag"
      :tag-options="chat.tags"
      :documents="kb.docs"
      :content="readableContent(writeTarget.content)"
      :saving="writing"
      @close="writeTarget = null"
      @save="confirmWrite"
    />

    <DragUploadMask
      :visible="draggingFiles"
      :mode="chat.mode"
      :scope-tag="chat.scopeTag"
      :is-interview="isInterview"
      :file-count="draggedFileCount"
    />
  </div>
</template>

<style scoped>
/* 只负责把消息区与输入区纵向铺满：顶栏与分片抽屉都在全局布局里 */
.chat-view {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
}

/* 面试横幅：贴顶一条，不抢消息区高度 */
.interview-banner {
  display: flex;
  align-items: center;
  gap: 12px;
  margin: 10px 16px 0;
  padding: 10px 14px;
  border-radius: var(--radius-lg);
}

.interview-banner :deep(svg:first-child) {
  flex: none;
  color: var(--accent);
}

.interview-banner-text {
  display: flex;
  align-items: baseline;
  gap: 8px;
  flex: 1;
  min-width: 0;
  font-size: 13px;
}

.interview-banner-text strong {
  flex: none;
}

.interview-banner-text span {
  color: var(--text-muted);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.interview-progress {
  padding: 2px 8px;
  border-radius: var(--radius-pill);
  background: var(--bg-2);
  border: 1px solid var(--border);
  font-size: 11.5px;
  font-family: var(--mono);
  color: var(--accent) !important;
}
.llm-gate {
  display: flex;
  align-items: center;
  gap: 14px;
  padding: 16px 20px;
  border-radius: var(--radius-lg);
  color: var(--text-muted);
}

.llm-gate :deep(svg:first-child) {
  flex: none;
  color: var(--accent);
}

.llm-gate-text {
  display: grid;
  gap: 2px;
  flex: 1;
  font-size: 13px;
  line-height: 1.6;
}

.llm-gate-text strong {
  color: var(--text);
  font-size: 14px;
}

@media (max-width: 640px) {
  .interview-banner {
    flex-wrap: wrap;
    gap: 8px;
    margin: 8px 10px 0;
    padding: 9px 12px;
  }

  .llm-gate {
    flex-wrap: wrap;
    gap: 10px;
    margin: 0 10px 10px;
    padding: 12px 14px;
  }
}
</style>
