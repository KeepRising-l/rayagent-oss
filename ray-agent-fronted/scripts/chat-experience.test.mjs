import test, { before, beforeEach, after } from 'node:test'
import assert from 'node:assert/strict'
import { fileURLToPath } from 'node:url'
import { createServer } from 'vite'
import vue from '@vitejs/plugin-vue'
import { createSSRApp } from 'vue'
import { renderToString } from 'vue/server-renderer'
import { createPinia, setActivePinia } from 'pinia'
import { attachmentError, attachmentQuestion, createUploadDraftId, parseAttachments } from '../src/utils/attachments.js'

// 加载真实 store、API 和 SSE 解析器，只替换导航及外部 HTTP 响应。
let server, useChatStore, useSessionStore, useUiStore, useNoticeStore, useAuthStore, useKbStore, useInterviewStore, api, toast, MessageBubble, useAssistantStore, assistantApi, normalizeInterviewHistory
const originalFetch = globalThis.fetch
const storage = () => {
  const values = new Map()
  return { getItem: key => values.get(key) ?? null, setItem: (key, value) => values.set(key, String(value)), clear: () => values.clear(), removeItem: key => values.delete(key) }
}
const deferred = () => {
  let resolve, reject
  const promise = new Promise((yes, no) => { resolve = yes; reject = no })
  return { promise, resolve, reject }
}
const drain = () => new Promise(setImmediate)
function openSse() {
  let controller
  const encoder = new TextEncoder()
  const body = new ReadableStream({start(value) { controller = value }})
  return {
    response: new Response(body, {headers:{'Content-Type':'text/event-stream'}}),
    send(event) { controller.enqueue(encoder.encode(`data: ${JSON.stringify(event)}\n\n`)) },
    close() { controller.close() },
    abort() { controller.error(new DOMException('Aborted', 'AbortError')) },
  }
}
const sse = (sessionId, content = '回答') => new Response([
  { session_id: sessionId }, { content }, { done: true },
].map(event => `data: ${JSON.stringify(event)}\n\n`).join(''), { headers: { 'Content-Type': 'text/event-stream' } })

before(async () => {
  globalThis.localStorage = storage()
  globalThis.sessionStorage = storage()
  server = await createServer({
    configFile: false,
    root: fileURLToPath(new URL('../', import.meta.url)),
    cacheDir: fileURLToPath(new URL('../../.tmp/chat-experience-vite', import.meta.url)),
    resolve: { alias: { '@': fileURLToPath(new URL('../src', import.meta.url)) } },
    server: { middlewareMode: true, hmr: false, ws: false, watch: null },
    appType: 'custom',
    plugins: [vue(), {
      name: 'test-navigation', enforce: 'pre',
      resolveId(id) { if (id.replaceAll('\\', '/').endsWith('/src/router')) return '\0test-router' },
      load(id) { if (id === '\0test-router') return 'export default { currentRoute: { value: { params: {} } }, push() {}, replace() {} }' },
    }],
  })
  ;({ useChatStore } = await server.ssrLoadModule('/src/stores/chat.js'))
  ;({ useSessionStore } = await server.ssrLoadModule('/src/stores/session.js'))
  ;({ useUiStore } = await server.ssrLoadModule('/src/stores/ui.js'))
  ;({ useNoticeStore } = await server.ssrLoadModule('/src/stores/notice.js'))
  ;({ useAuthStore } = await server.ssrLoadModule('/src/stores/auth.js'))
  ;({ api } = await server.ssrLoadModule('/src/api/http.js'))
  ;({ toast } = await server.ssrLoadModule('/src/composables/useToast.js'))
  ;({ default: MessageBubble } = await server.ssrLoadModule('/src/components/chat/MessageBubble.vue'))
  ;({ useAssistantStore } = await server.ssrLoadModule('/src/stores/assistant.js'))
  ;({ assistantApi } = await server.ssrLoadModule('/src/api/assistant.js'))
  ;({ useKbStore } = await server.ssrLoadModule('/src/stores/kb.js'))
  ;({ useInterviewStore } = await server.ssrLoadModule('/src/stores/interview.js'))
  ;({ normalizeInterviewHistory } = await server.ssrLoadModule('/src/api/interview.js'))
  // 测试不依赖 Toast 定时器；交互行为与错误信息在 store 上断言。
  for (const method of ['error', 'warning', 'success', 'info']) toast[method] = () => {}
})
beforeEach(() => {
  localStorage.clear()
  sessionStorage.clear()
  setActivePinia(createPinia())
  useAuthStore().user = { userId: 1 }
  globalThis.fetch = async () => sse(41)
  api.get = async () => []
  api.post = async () => ({})
})
after(async () => { globalThis.fetch = originalFetch; await server?.close() })

test('首问命名后，连续追问不会替换标题，仍更新活跃时间', async () => {
  const chat = useChatStore(), sessions = useSessionStore()
  await chat.send('1+1')
  assert.equal(sessions.items[0].title, '1+1')
  await chat.send('谁是勒布朗')
  assert.equal(sessions.items[0].title, '1+1')
  assert.ok(sessions.items[0].updatedAt)
  assert.equal(chat.messages.filter(item => item.role === 'user').length, 2)
})

test('附件消息只发送已上传ID，支持不输入文字发送，历史恢复保留附件', async () => {
  const files = [{ id: 'attachment-test', name: '题目.png', mediaType: 'image/png', size: 120 }]
  let payload
  globalThis.fetch = async (url, options) => { payload = JSON.parse(options.body); return sse(41) }
  const chat = useChatStore()
  await chat.send('', { attachments: files })
  assert.deepEqual(payload.attachmentIds, ['attachment-test'])
  assert.match(payload.message, /逐题给出答案/)
  assert.deepEqual(chat.messages[0].attachments, files)
  assert.deepEqual(chat.messages[1].attachments, files, '失败重试仍能取回本轮附件')
  chat.activate(42)
  chat.replaceHistory([{ id: 9, role: 'USER', content: '请解题', attachments: JSON.stringify(files) }], 42)
  assert.deepEqual(chat.messages[0].attachments, files)
})

test('附件格式与大小检查，损坏历史数据可安全降级', () => {
  assert.equal(attachmentError({ name: '题目.docx', size: 1024 }), '')
  assert.equal(attachmentError({ name: '照片.webp', size: 1024 }), '')
  assert.match(attachmentError({ name: 'x.exe', size: 1024 }), /支持/)
  assert.match(attachmentError({ name: 'x.pdf', size: 11 * 1024 * 1024 }), /10MB/)
  assert.deepEqual(parseAttachments('{bad'), [])
  assert.deepEqual(parseAttachments([{ name: 'missing-id' }]), [])
  assert.equal(attachmentQuestion('  请解题 ', []), '请解题')
})

test('AI名字头像保存后用于真实气泡，刷新恢复同一账号的设置，恢复头像保留名字', async () => {
  let profile = {name:'RayAgent', avatarId:null}
  assistantApi.get = async () => ({...profile})
  assistantApi.rename = async name => (profile = {...profile, name})
  assistantApi.upload = async () => (profile = {...profile, avatarId:'avatar-1'})
  assistantApi.avatar = async () => new Blob(['image'], {type:'image/png'})
  assistantApi.resetAvatar = async () => (profile = {...profile, avatarId:null})
  const assistant = useAssistantStore()
  await assistant.load()
  await assistant.rename('小满')
  await assistant.upload(new Blob(['image']))
  assert.match(assistant.avatarSrc, /^blob:/)
  const html = await renderToString(createSSRApp(MessageBubble, {message:{role:'assistant',content:'你好',loading:false}}))
  assert.match(html, /小满/)
  assert.match(html, /src="blob:/)
  assistant.reset()
  assert.equal(assistant.name, 'RayAgent')
  await assistant.load()
  assert.equal(assistant.name, '小满')
  assert.equal(assistant.avatarId, 'avatar-1')
  await assistant.resetAvatar()
  assert.equal(assistant.name, '小满')
  assert.equal(assistant.avatarId, null)
  assert.doesNotMatch(assistant.avatarSrc, /^blob:/)
  assistant.reset()
})

test('切换账号时迟到的AI资料和头像响应不能覆盖新账号', async () => {
  const auth = useAuthStore(), assistant = useAssistantStore(), pending = deferred()
  assistantApi.get = () => pending.promise
  const old = assistant.load()
  auth.user = {userId:2}
  assistantApi.get = async () => ({name:'第二个助手', avatarId:null})
  await assistant.load()
  pending.resolve({name:'第一个助手', avatarId:'private-avatar'})
  await old
  assert.equal(assistant.name, '第二个助手')
  assert.equal(assistant.avatarId, null)
  assert.equal(assistant.ownerId, 2)
  const image = deferred()
  assistantApi.rename = async () => ({name:'第二个助手',avatarId:'private-avatar'})
  assistantApi.avatar = () => image.promise
  const saving = assistant.rename('第二个助手')
  await drain()
  auth.user = {userId:3}
  assistant.reset()
  image.resolve(new Blob(['private image'],{type:'image/png'}))
  await saving
  assert.equal(assistant.avatarUrl, '')
  assert.equal(assistant.name, 'RayAgent')
})

test('普通HTTP环境没有crypto时仍能创建附件草稿，同一毫秒选择多文件不冲突', () => {
  const originalCrypto = Object.getOwnPropertyDescriptor(globalThis, 'crypto')
  const originalNow = Date.now
  try {
    Object.defineProperty(globalThis, 'crypto', { configurable: true, value: undefined })
    Date.now = () => 1792540800000
    const ids = Array.from({ length: 100 }, () => createUploadDraftId())
    assert.equal(new Set(ids).size, 100)
    assert.ok(ids.every(id => id.startsWith('upload-')))
  } finally {
    Date.now = originalNow
    if (originalCrypto) Object.defineProperty(globalThis, 'crypto', originalCrypto)
    else delete globalThis.crypto
  }
})

test('设置与管理端逐级返回原会话，直接访问与站外来源安全回到聊天页', () => {
  const ui = useUiStore()
  for (const path of ['/kb/42', '/settings', '/admin']) ui.recordNavigation(path)
  assert.equal(ui.returnTarget('/admin'), '/settings')
  ui.recordNavigation('/settings')
  assert.equal(ui.returnTarget('/settings'), '/kb/42')
  ui.recordNavigation('/kb/42')
  assert.equal(ui.returnTarget('/kb/42'), '/chat')
  ui.recordNavigation('/login')
  ui.recordNavigation('/settings')
  assert.equal(ui.returnTarget('/settings'), '/chat')
  ui.recordNavigation('https://example.com/chat')
  ui.recordNavigation('//example.com/chat')
  assert.deepEqual(ui.navigationTrail, [])
})

test('面试报告返回对应会话；无详情时回到先前的知识库或知识库主页', () => {
  const ui = useUiStore()
  for (const path of ['/kb/42', '/interview/report/8']) ui.recordNavigation(path)
  assert.equal(ui.returnTarget('/interview/report/8', 52), '/kb/52')
  assert.equal(ui.returnTarget('/interview/report/8'), '/kb/42')
  ui.recordNavigation('/login')
  ui.recordNavigation('/interview/report/8')
  assert.equal(ui.returnTarget('/interview/report/8'), '/kb')
  assert.equal(ui.returnTarget('/interview/report/8', '//example.com'), '/kb')
})

test('已有自定义名称、知识库名称和历史首问保持不变', async () => {
  const chat = useChatStore(), sessions = useSessionStore()
  sessions.items = [{ id: 41, title: '我的面试复盘', mode: 'kb' }]
  chat.activate(41)
  chat.setMode('kb')
  await chat.send('帮我继续')
  assert.equal(sessions.items[0].title, '我的面试复盘')
  sessions.items[0].title = '新会话'
  await chat.send('接着解释')
  assert.equal(sessions.items[0].title, '帮我继续')
})

test('后台流结束只更新所属会话，不改当前会话的标题', async () => {
  const chat = useChatStore(), sessions = useSessionStore(), pending = deferred()
  sessions.items = [{ id: 41, title: '第一条', mode: 'agent' }, { id: 42, title: '第二条', mode: 'agent' }]
  globalThis.fetch = () => pending.promise
  chat.activate(41)
  const sending = chat.send('新的追问')
  chat.activate(42)
  pending.resolve(sse(41))
  await sending
  assert.deepEqual(sessions.items.map(item => item.title), ['第一条', '第二条'])
  assert.equal(chat.activeSessionId, 42)
})

test('切回等待中的A消息，重新挂载气泡仍按请求原始起点计时', async () => {
  const chat = useChatStore(), originalNow = Date.now
  try {
    Date.now = () => 100000
    chat.activate(41)
    const message = chat._push({role:'assistant', loading:true, streaming:true})
    chat.activate(42)
    Date.now = () => 112000
    chat.activate(41)
    const firstMount = await renderToString(createSSRApp(MessageBubble, {message}))
    assert.match(firstMount, /12\.0s/)
    Date.now = () => 120000
    const secondMount = await renderToString(createSSRApp(MessageBubble, {message}))
    assert.match(secondMount, /20\.0s/)
    assert.equal(chat.messages[0].startedAt, 100000)
  } finally { Date.now = originalNow }
})

test('拿到服务端编号前连续新建A和B，两个请求独立，迟到编号不能抢走当前会话', async () => {
  const chat = useChatStore(), requests = []
  globalThis.fetch = (url, options) => {
    const pending = deferred()
    requests.push({ options, pending })
    return pending.promise
  }
  const first = chat.send('会话A')
  await drain()
  chat.reset()
  assert.equal(chat.streaming, false, '新会话不受尚未取得编号的A锁定')
  assert.deepEqual(chat.messages, [])
  const second = chat.send('会话B')
  await drain()
  assert.equal(requests.length, 2)
  requests[0].pending.resolve(sse(101, 'A完成'))
  await first
  assert.equal(chat.activeSessionId, null, '迟到的A编号不应抢走B')
  assert.equal(chat.messages[0].content, '会话B')
  requests[1].pending.resolve(sse(102, 'B完成'))
  await second
  assert.equal(chat.activeSessionId, 102)
  assert.equal(chat.messages.at(-1).content, 'B完成')
  chat.activate(101)
  assert.equal(chat.messages.at(-1).content, 'A完成')
  assert.ok(requests.every(request => !request.options.signal.aborted))
})

test('A和B同时接收流式增量，切回A不重发问题，停止B不会中止A', async () => {
  const chat = useChatStore(), requests = new Map()
  globalThis.fetch = (url, options) => {
    const id = JSON.parse(options.body).sessionId
    const stream = openSse()
    options.signal.addEventListener('abort', () => stream.abort(), {once:true})
    requests.set(String(id), {stream, signal:options.signal})
    return Promise.resolve(stream.response)
  }
  chat.activate(41)
  const sendingA = chat.send('A问题')
  await drain()
  requests.get('41').stream.send({content:'A第一段'})
  await drain()
  chat.reset()
  chat.activate(42)
  const sendingB = chat.send('B问题')
  await drain()
  requests.get('42').stream.send({content:'B第一段'})
  requests.get('41').stream.send({content:'A后台第二段'})
  requests.get('41').stream.send({status:'answering'}) // 刷新批量队列，避免依赖计时器。
  await drain()
  chat.activate(41)
  assert.equal(chat.messages.at(-1).content, 'A第一段A后台第二段')
  assert.equal(chat.streaming, true)
  assert.equal(requests.size, 2, '切回A不应重新调用模型')
  assert.equal(chat.replaceHistory([], 41), false, '迟到的历史响应不能覆盖生成进度')
  chat.stop(42)
  await sendingB
  assert.equal(requests.get('41').signal.aborted, false)
  assert.equal(requests.get('42').signal.aborted, true)
  requests.get('41').stream.send({content:'A完成'})
  requests.get('41').stream.send({done:true})
  requests.get('41').stream.close()
  await sendingA
  assert.equal(chat.messages.at(-1).content, 'A第一段A后台第二段A完成')
  assert.equal(chat.messages.at(-1).canceled, false)
  chat.activate(42)
  assert.equal(chat.messages.at(-1).canceled, true)
})

test('知识库A和B的建会话请求可交错完成，作用域和流仍分别归属原草稿', async () => {
  const chat = useChatStore(), sessions = useSessionStore(), creates = [], requests = []
  sessions.create = (options) => {
    const pending = deferred()
    creates.push({options, pending})
    return pending.promise
  }
  globalThis.fetch = (url, options) => {
    const payload = JSON.parse(options.body)
    requests.push(payload)
    return Promise.resolve(sse(payload.sessionId, payload.message + '完成'))
  }
  chat.setMode('kb')
  chat.setScopeTag('A资料')
  const sendingA = chat.send('A问题')
  await drain()
  chat.reset()
  chat.setScopeTag('B资料')
  const sendingB = chat.send('B问题')
  await drain()
  assert.deepEqual(creates.map(item => item.options.scopeTag), ['A资料', 'B资料'])
  creates[0].pending.resolve({id:51})
  await sendingA
  assert.equal(chat.activeSessionId, null)
  assert.equal(chat.messages[0].content, 'B问题')
  creates[1].pending.resolve({id:52})
  await sendingB
  assert.equal(chat.activeSessionId, 52)
  assert.deepEqual(requests.map(item => item.sessionId), [51,52])
  chat.activate(51)
  assert.equal(chat.messages.at(-1).content, 'A问题完成')
})

test('欢迎卡片只首次展示，发问、新建、刷新均不再次展示，账号互不干扰', async () => {
  const ui = useUiStore()
  ui.offerWelcomeCards(1)
  assert.equal(ui.showWelcomeCards, true)
  await useChatStore().send('1+1')
  assert.equal(ui.showWelcomeCards, false)
  useChatStore().reset()
  ui.offerWelcomeCards(1)
  assert.equal(ui.showWelcomeCards, false)
  setActivePinia(createPinia())
  const refreshed = useUiStore()
  refreshed.offerWelcomeCards(1)
  assert.equal(refreshed.showWelcomeCards, false)
  refreshed.offerWelcomeCards(2)
  assert.equal(refreshed.showWelcomeCards, true)
  refreshed.offerWelcomeCards(1)
  assert.equal(refreshed.showWelcomeCards, false)
})

test('首次空会话直接点新建也会隐藏卡片；浏览器禁用存储仍能在内存去重', () => {
  const ui = useUiStore(), original = localStorage
  globalThis.localStorage = { getItem() { throw Error('blocked') }, setItem() { throw Error('blocked') } }
  try {
    ui.offerWelcomeCards(1)
    assert.equal(ui.showWelcomeCards, true)
    useChatStore().reset()
    ui.offerWelcomeCards(1)
    assert.equal(ui.showWelcomeCards, false)
  } finally { globalThis.localStorage = original }
})

function announcements(items) {
  api.get = async url => url.endsWith('unread-count') ? { count: items.filter(item => !item.viewed).length } : structuredClone(items)
}

test('未读公告自动提醒；稍后查看保留红点；刷新不重复弹，新公告继续提醒', async () => {
  const notice = useNoticeStore()
  const items = [{ id: 10, title: '公告一', viewed: false }]
  announcements(items)
  notice.syncUser(1)
  await notice.checkForAnnouncements()
  assert.equal(notice.popup.id, 10)
  notice.dismissPopup()
  await notice.checkForAnnouncements()
  assert.equal(notice.popup, null)
  assert.equal(notice.unreadCount, 1)
  setActivePinia(createPinia())
  const refreshed = useNoticeStore()
  refreshed.syncUser(1)
  await refreshed.checkForAnnouncements()
  assert.equal(refreshed.popup, null)
  items.unshift({ id: 11, title: '新公告', viewed: false })
  await refreshed.checkForAnnouncements()
  assert.equal(refreshed.popup.id, 11)
})

test('已读成功才关弹窗；失败保留公告和未读数，允许重试', async () => {
  const notice = useNoticeStore()
  notice.syncUser(1)
  announcements([{ id: 10, viewed: false }])
  await notice.checkForAnnouncements()
  api.post = async () => { throw Error('暂时不可用') }
  assert.equal(await notice.markViewed(10), false)
  assert.equal(notice.popup.id, 10)
  assert.equal(notice.unreadCount, 1)
  api.post = async () => ({})
  assert.equal(await notice.markViewed(10), true)
  notice.dismissPopup()
  notice.offerNextPopup()
  assert.equal(notice.popup, null)
  assert.equal(notice.unreadCount, 0)
})

test('没有未读不弹窗，已读历史不会被再次提醒', async () => {
  const notice = useNoticeStore()
  notice.syncUser(1)
  announcements([{ id: 10, viewed: true }])
  await notice.checkForAnnouncements()
  assert.equal(notice.popup, null)
  assert.equal(notice.unreadCount, 0)
})

test('切换账号时迟到的公告列表、未读数与已读响应不能污染新账号', async () => {
  const notice = useNoticeStore(), oldList = deferred(), oldCount = deferred()
  notice.syncUser(1)
  api.get = url => url.endsWith('unread-count') ? oldCount.promise : oldList.promise
  const listing = notice.loadAnnouncements(), counting = notice.loadUnreadCount()
  notice.syncUser(2)
  oldList.resolve([{ id: 10, viewed: false }]); oldCount.resolve({ count: 9 })
  await Promise.all([listing, counting])
  assert.deepEqual(notice.announcements, [])
  assert.equal(notice.unreadCount, 0)
  const read = deferred()
  notice.announcements = [{ id: 20, viewed: false }]
  api.post = () => read.promise
  const marking = notice.markViewed(20)
  notice.syncUser(3)
  read.reject(Error('旧账号请求失败'))
  assert.equal(await marking, false)
  assert.equal(notice.unreadCount, 0)
  assert.equal(notice.popup, null)
})

test('面试历史过滤开场指令与总结报告指令，且会话支持取消归档与重命名', async () => {
  const normalized = normalizeInterviewHistory([
    { id: 1, role: 'USER', content: '请开始面试。' },
    { id: 2, role: 'ASSISTANT', content: '请先做自我介绍。' },
    { id: 3, role: 'USER', content: '我负责后端微服务架构。' },
    { id: 4, role: 'ASSISTANT', content: '很好，请讲一下分布式事务。' },
    { id: 5, role: 'USER', content: '本次面试到此结束。请只根据以上对话内容生成面试总结报告' },
    { id: 6, role: 'ASSISTANT', content: '## 亮点\n- 基础扎实' },
  ])
  assert.equal(normalized.length, 3)
  assert.deepEqual(
    normalized.map(m => ({ role: m.role, content: m.content })),
    [
      { role: 'assistant', content: '请先做自我介绍。' },
      { role: 'user', content: '我负责后端微服务架构。' },
      { role: 'assistant', content: '很好，请讲一下分布式事务。' },
    ],
  )

  const sessions = useSessionStore()
  sessions.items = [{ id: 88, title: '旧标题', status: 'ARCHIVED', mode: 'kb' }]
  api.patch = async (url, body) => ({ id: 88, title: body.title, status: 'ARCHIVED', mode: 'kb' })
  api.post = async () => true
  api.get = async () => [{ id: 88, title: '新标题', status: 'ACTIVE', mode: 'kb' }]

  const renamed = await sessions.rename(88, '  新标题  ')
  assert.equal(renamed, true)
  assert.equal(sessions.items[0].title, '新标题')

  await sessions.unarchive(88)
  assert.equal(sessions.items[0].status, 'ACTIVE')
})

test('知识库文档支持编辑标题/权重/标签与预览提取全文，面试记录支持删除并清理当前状态', async () => {
  const kb = useKbStore()
  kb.docs = [{ id: 39, title: '11.12简历', tag: '11.12简历', docWeight: 1.0, status: 'READY' }]
  api.put = async (url, body) => ({
    id: 39,
    title: body.title,
    tag: body.tag,
    docWeight: body.docWeight,
  })
  api.get = async (url) => {
    if (url === '/kb/tags') return ['秋招简历']
    if (url === '/kb/documents/39/full-text') return { id: 39, title: '秋招简历-后端', fullText: '个人优势：熟悉Spring Boot与分布式系统', charCount: 25 }
    return []
  }

  const metaOk = await kb.updateDocMeta(39, { title: '秋招简历-后端', docWeight: 1.5, tag: '秋招简历' })
  assert.equal(metaOk, true)
  assert.equal(kb.docs[0].title, '秋招简历-后端')
  assert.equal(kb.docs[0].docWeight, 1.5)
  assert.equal(kb.docs[0].tag, '秋招简历')

  const fullTextData = await kb.fetchFullText(39)
  assert.equal(fullTextData.charCount, 25)
  assert.equal(fullTextData.fullText, '个人优势：熟悉Spring Boot与分布式系统')

  const interview = useInterviewStore()
  interview.records = [
    { id: 7, documentTitle: '秋招简历-后端', status: 'COMPLETED' },
    { id: 8, documentTitle: '系统设计笔记', status: 'IN_PROGRESS' },
  ]
  interview.current = interview.records[0]
  interview.detail = interview.records[0]
  api.delete = async () => true

  const delOk = await interview.removeRecord(7)
  assert.equal(delOk, true)
  assert.equal(interview.records.length, 1)
  assert.equal(interview.records[0].id, 8)
  assert.equal(interview.current, null)
  assert.equal(interview.detail, null)
})

test('对话历史可一键导出为结构化 Markdown（含消息正文、附件与参考来源）', async () => {
  const { buildSessionMarkdown, buildSessionExportFilename } = await server.ssrLoadModule('/src/utils/exportChat.js')
  const md = buildSessionMarkdown({
    title: 'Spring/事务:排查?',
    mode: 'kb',
    exportedAt: '2026-11-14 21:00:00',
    messages: [
      {
        role: 'user',
        content: '为什么 @Transactional 在同类调用失效？',
        attachments: [{ id: 'a1', name: 'notes.md' }],
      },
      {
        role: 'assistant',
        content: '因为 Spring AOP 默认基于代理对象拦截。',
        citations: [{ title: 'Java笔记.md', similarity: 0.912, content: '自调用绕过代理' }],
      },
    ],
  })
  assert.match(md, /# Spring\/事务:排查\?/)
  assert.match(md, /- 模式：知识库问答/)
  assert.match(md, /## 用户/)
  assert.match(md, /- 附件：notes\.md/)
  assert.match(md, /## 助手/)
  assert.match(md, /\*\*Java笔记\.md\*\*（相似度 91\.2%）：自调用绕过代理/)
  assert.equal(buildSessionExportFilename({ title: 'Spring/事务:排查?', mode: 'kb' }), 'Spring_事务_排查_.md')
})

test('用户提交建议后可刷新查看历史反馈列表及管理员答复', async () => {
  const notice = useNoticeStore()
  notice.syncUser(10)
  const myFeedbackRows = [
    { id: 31, type: 'SUGGESTION', content: '希望支持导出会话 Markdown', status: 'DONE', adminReply: '已上线右上角导出按钮' },
  ]
  let postPayload = null
  api.post = async (url, body) => {
    if (url === '/feedback') postPayload = body
    return true
  }
  api.get = async (url) => {
    if (url === '/feedback/my') return myFeedbackRows
    return []
  }

  const submitted = await notice.submitFeedback('希望支持导出会话 Markdown')
  assert.equal(submitted, true)
  assert.deepEqual(postPayload, { type: 'SUGGESTION', content: '希望支持导出会话 Markdown' })
  assert.equal(notice.feedbacks.length, 1)
  assert.equal(notice.feedbacks[0].adminReply, '已上线右上角导出按钮')
})

test('流式事件收集路由、工具、耗时与请求 ID 并渲染可折叠执行轨迹面板', async () => {
  const sseTrace = new Response([
    { session_id: 77 },
    { request_id: 'req-trace-001' },
    { route: 'KNOWLEDGE', reason: '命中知识库意图' },
    { status: 'retrieving' },
    { tool_call: 'web_search' },
    { content: '这是带轨迹的回答' },
    {
      execution: {
        status: 'COMPLETED',
        terminalReason: 'COMPLETED',
        modelCalls: 2,
        maxModelCalls: 10,
        toolCalls: 1,
        maxToolCalls: 6,
        usageCalls: 2,
        reportedTotalTokens: 1248,
        retrievedChunks: 4,
        retrievalMs: 18,
        truncated: false,
      },
    },
    { metrics: { routingMs: 42, preparationMs: 180, firstContentMs: 650, totalMs: 1420 } },
    { done: true },
  ].map((event) => `data: ${JSON.stringify(event)}\n\n`).join(''), { headers: { 'Content-Type': 'text/event-stream' } })

  globalThis.fetch = async () => sseTrace
  const chat = useChatStore()
  await chat.send('检索一下事务传播机制')

  const assistantMsg = chat.messages.find((item) => item.role === 'assistant')
  assert.equal(assistantMsg.trace.requestId, 'req-trace-001')
  assert.equal(assistantMsg.trace.route, 'KNOWLEDGE')
  assert.equal(assistantMsg.trace.routeReason, '命中知识库意图')
  assert.deepEqual(assistantMsg.trace.phases, ['retrieving'])
  assert.deepEqual(assistantMsg.trace.tools, ['web_search'])
  assert.equal(assistantMsg.trace.execution.modelCalls, 2)
  assert.equal(assistantMsg.trace.execution.reportedTotalTokens, 1248)
  assert.equal(assistantMsg.trace.execution.retrievedChunks, 4)
  assert.equal(assistantMsg.timings.totalMs, 1420)

  const appWithTrace = createSSRApp(MessageBubble, { message: assistantMsg })
  appWithTrace.use(createPinia())
  const htmlWithTrace = await renderToString(appWithTrace)
  assert.match(htmlWithTrace, /执行轨迹/)
  assert.match(htmlWithTrace, /知识库检索/)
  assert.match(htmlWithTrace, /模型 ×2/)
  assert.match(htmlWithTrace, /命中 4 条/)
  assert.match(htmlWithTrace, /1,248 tokens/)
  assert.match(htmlWithTrace, /1\.42s/)

  const { default: ExecutionTracePanel } = await server.ssrLoadModule('/src/components/chat/ExecutionTracePanel.vue')
  const expandedPanel = createSSRApp(ExecutionTracePanel, {
    trace: assistantMsg.trace,
    timings: assistantMsg.timings,
    streaming: false,
    defaultExpanded: true,
  })
  const expandedHtml = await renderToString(expandedPanel)
  assert.match(expandedHtml, /已完成/)
  assert.match(expandedHtml, /模型调用 2\/10/)
  assert.match(expandedHtml, /工具调用 1\/6/)
  assert.match(expandedHtml, /Token 1,248/)
  assert.match(expandedHtml, /检索命中 4 条 \(18ms\)/)

  const circuitBrokenPanel = createSSRApp(ExecutionTracePanel, {
    trace: {
      requestId: 'req-limit-002',
      route: 'AGENT',
      tools: ['web_search'],
      phases: ['preparing', 'generating'],
      execution: {
        status: 'FAILED',
        stopReason: 'MODEL_CALL_LIMIT',
        terminalReason: 'MODEL_CALL_LIMIT',
        modelCalls: 10,
        maxModelCalls: 10,
        toolCalls: 3,
        maxToolCalls: 6,
        usageCalls: 10,
        reportedTotalTokens: 8192,
      },
    },
    timings: { totalMs: 4200 },
    streaming: false,
    defaultExpanded: true,
  })
  const brokenHtml = await renderToString(circuitBrokenPanel)
  assert.match(brokenHtml, /预算熔断/)
  assert.match(brokenHtml, /达到模型调用次数上限/)
  assert.match(brokenHtml, /模型调用 10\/10/)

  const appPlain = createSSRApp(MessageBubble, {
    message: { id: 'plain-1', role: 'assistant', content: '历史消息', citations: [], streaming: false },
  })
  appPlain.use(createPinia())
  const htmlPlain = await renderToString(appPlain)
  assert.doesNotMatch(htmlPlain, /执行轨迹/)
})



