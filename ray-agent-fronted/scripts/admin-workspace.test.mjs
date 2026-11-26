import test, { before, beforeEach, after } from 'node:test'
import assert from 'node:assert/strict'
import { fileURLToPath } from 'node:url'
import { createServer } from 'vite'
import vue from '@vitejs/plugin-vue'
import { createPinia, setActivePinia } from 'pinia'
import { createSSRApp, h } from 'vue'
import { renderToString } from 'vue/server-renderer'
import { RouterView } from 'vue-router'

let server, router, useAuthStore, useAdminStore, adminApi, authApi, AdminLayout, UsageBoard, ToolConfigPanel, FeedbackPanel, UserTable
const storage = () => {
  const data = new Map()
  return { getItem: key => data.get(key) ?? null, setItem: (key, value) => data.set(key, String(value)), removeItem: key => data.delete(key), clear: () => data.clear() }
}

before(async () => {
  globalThis.localStorage = storage()
  globalThis.sessionStorage = storage()
  server = await createServer({
    configFile: false,
    root: fileURLToPath(new URL('../', import.meta.url)),
    cacheDir: fileURLToPath(new URL('../../.tmp/admin-workspace-vite', import.meta.url)),
    resolve: { alias: { '@': fileURLToPath(new URL('../src', import.meta.url)) } },
    server: { middlewareMode: true, hmr: false, ws: false, watch: null },
    appType: 'custom',
    plugins: [vue(), {
      name: 'memory-history', enforce: 'pre',
      transform(code, id) {
        if (id.replaceAll('\\', '/').endsWith('/src/router/index.js')) {
          return code.replace('createRouter, createWebHistory', 'createRouter, createMemoryHistory as createWebHistory')
        }
      },
    }],
  })
  ;({ default: router } = await server.ssrLoadModule('/src/router/index.js'))
  ;({ useAuthStore } = await server.ssrLoadModule('/src/stores/auth.js'))
  ;({ useAdminStore } = await server.ssrLoadModule('/src/stores/admin.js'))
  ;({ adminApi } = await server.ssrLoadModule('/src/api/admin.js'))
  adminApi.users = async () => ({ list: [], total: 0 })
  adminApi.getConfig = async () => ({
    services: {
      embedding: { url: 'https://api.siliconflow.cn/v1/embeddings', model: 'BAAI/bge-m3', apiKeyMasked: 'sk-em****1234', configured: true, source: 'OVERRIDE' },
      search: { url: 'https://api.tavily.com/search', maxResults: 5, apiKeyMasked: 'tvly-****5678', configured: true, source: 'DEFAULT' },
      llm: { baseUrl: 'https://api.deepseek.com', model: 'deepseek-chat', apiKeyMasked: 'sk-ll****4321', configured: true, source: 'OVERRIDE' },
    },
    tools: [
      { name: 'web_search', label: '联网搜索 (Tavily Web Search)', scene: '智能问答', description: '实时网页检索', enabled: true, ready: true, dependencyLabel: '依赖联网搜索服务', parameters: ['query: 必填'] },
      { name: 'rag_search', label: '知识库混合检索', scene: '知识库问答', description: '向量+BM25检索', enabled: true, ready: true, dependencyLabel: '依赖向量大模型', parameters: ['query: 必填'] },
    ],
    ingestionSummary: { ready: 8, processing: 1, pending: 0, failed: 2, total: 11 },
  })
  adminApi.feedbacks = async () => ({ list: [], total: 0 })
  ;({ authApi } = await server.ssrLoadModule('/src/api/auth.js'))
  ;({ default: AdminLayout } = await server.ssrLoadModule('/src/layouts/AdminLayout.vue'))
  ;({ default: UsageBoard } = await server.ssrLoadModule('/src/components/admin/UsageBoard.vue'))
  ;({ default: ToolConfigPanel } = await server.ssrLoadModule('/src/components/admin/ToolConfigPanel.vue'))
  ;({ default: FeedbackPanel } = await server.ssrLoadModule('/src/components/admin/FeedbackPanel.vue'))
  ;({ default: UserTable } = await server.ssrLoadModule('/src/components/admin/UserTable.vue'))
  globalThis.document = { title: '' }
  globalThis.window = { addEventListener() {}, removeEventListener() {} }
  const { toast } = await server.ssrLoadModule('/src/composables/useToast.js')
  for (const method of ['error', 'success', 'info', 'warning']) toast[method] = () => {}
})

beforeEach(async () => {
  localStorage.clear()
  sessionStorage.clear()
  setActivePinia(createPinia())
  const auth = useAuthStore()
  auth.ready = true
  auth.token = ''
  await router.replace('/login')
})

after(async () => { await server?.close(); delete globalThis.document; delete globalThis.window })

function loginAs(role) {
  const auth = useAuthStore()
  auth.user = { userId: 1, username: '管理员测试', role }
  auth.token = 'test-token'
  return auth
}

test('管理员登录后及访问旧的用户端链接时，都进入独立管理布局', async () => {
  loginAs('ADMIN')
  for (const path of ['/', '/login', '/register', '/forgot', '/chat/42', '/kb/12', '/settings', '/interview/report/8']) {
    await router.replace(path)
    assert.equal(router.currentRoute.value.name, 'admin', path)
    assert.equal(router.currentRoute.value.matched[0].path, '/admin')
  }
})

test('普通用户仍进入聊天页，无法进入管理端；访客访问首页看到展示页，访问受保护页需先登录', async () => {
  loginAs('USER')
  for (const path of ['/', '/login', '/admin?tab=usage']) {
    await router.replace(path)
    assert.equal(router.currentRoute.value.name, 'chat')
  }
  useAuthStore().reset()
  await router.replace('/')
  assert.equal(router.currentRoute.value.name, 'landing')
  await router.replace('/chat')
  assert.equal(router.currentRoute.value.name, 'login')
  assert.equal(router.currentRoute.value.query.redirect, '/chat')
  await router.replace('/admin?tab=usage')
  assert.equal(router.currentRoute.value.name, 'login')
  assert.equal(router.currentRoute.value.query.redirect, '/admin?tab=usage')
})

test('刷新恢复管理员身份后，旧聊天链接被拦截；管理分区可直接访问', async () => {
  const auth = useAuthStore()
  auth.token = 'restored-token'
  auth.ready = false
  authApi.me = async () => ({ userId: 2, username: 'admin', role: 'ADMIN' })
  await router.replace('/chat/42')
  assert.equal(auth.isAdmin, true)
  assert.equal(router.currentRoute.value.name, 'admin')
  await router.replace('/admin?tab=usage')
  assert.equal(router.currentRoute.value.query.tab, 'usage')
})

test('管理布局呈现全部五个管理入口，不渲染会话列表与模式切换器', async () => {
  loginAs('ADMIN')
  await router.replace('/admin')
  const app = createSSRApp({ render: () => h(RouterView) })
  app.use(router)
  const html = await renderToString(app)
  for (const label of ['用户管理', '工具与服务配置', '公告管理', '用户反馈', '用量看板', '退出登录']) {
    assert.ok(html.includes(label), label)
  }
  for (const text of ['新会话', '智能问答', '知识库问答', '模拟面试', 'mode-switcher', 'session-list']) {
    assert.ok(!html.includes(text), text)
  }
})

test('工具与服务配置面板支持查看与热更新搜索、向量、默认模型密钥以及工具开关', async () => {
  loginAs('ADMIN')
  const store = useAdminStore()
  await store.loadConfig()
  const html = await renderToString(createSSRApp(ToolConfigPanel))
  assert.ok(html.includes('向量大模型服务 (Embedding)'))
  assert.ok(html.includes('联网搜索服务 (Tavily Search)'))
  assert.ok(html.includes('平台默认对话模型 (Default Chat LLM)'))
  assert.ok(html.includes('sk-em****1234'))
  assert.ok(html.includes('tvly-****5678'))
  assert.ok(html.includes('sk-ll****4321'))
  assert.ok(html.includes('deepseek-chat'))
  assert.ok(html.includes('web_search'))
  assert.ok(html.includes('一键重试失败入库 (2)'))

  let savedPayload = null
  adminApi.updateServiceConfig = async (service, payload) => {
    savedPayload = { service, payload }
    return adminApi.getConfig()
  }
  await store.saveServiceConfig('embedding', { apiKey: 'sk-new-key-9999' })
  assert.deepEqual(savedPayload, { service: 'embedding', payload: { apiKey: 'sk-new-key-9999' } })

  adminApi.testService = async () => ({
    ok: false,
    fallbackActive: true,
    message: '远端向量服务探测失败，当前仅由本地降级向量兜底',
  })
  const embProbeOk = await store.testService('embedding')
  assert.equal(embProbeOk, false)
  assert.equal(store.serviceTestResult.embedding.ok, false)
  assert.equal(store.serviceTestResult.embedding.fallbackActive, true)
})

test('用户管理支持重置用户密码、切换角色与解除登录锁定', async () => {
  loginAs('ADMIN')
  const store = useAdminStore()
  adminApi.users = async () => ({
    total: 1,
    page: 1,
    size: 10,
    list: [{ id: 9, username: 'alice', email: 'alice@example.com', role: 'USER', status: 'ACTIVE' }],
  })
  await store.loadUsers()
  const html = await renderToString(createSSRApp(UserTable))
  assert.ok(html.includes('重置密码'))
  assert.ok(html.includes('设为管理员'))
  assert.ok(html.includes('解锁登录'))

  let resetCall = null
  adminApi.resetUserPassword = async (id, pwd) => { resetCall = { id, pwd }; return true }
  const ok = await store.resetUserPassword(9, 'Ray12345678')
  assert.equal(ok, true)
  assert.deepEqual(resetCall, { id: 9, pwd: 'Ray12345678' })
})

test('用户反馈面板支持加载、流转状态与保存管理员答复备注', async () => {
  loginAs('ADMIN')
  const store = useAdminStore()
  adminApi.feedbacks = async () => ({
    total: 1,
    page: 1,
    size: 10,
    list: [{
      id: 5,
      userId: 3,
      username: 'bob',
      type: 'BUG',
      content: '上传进度偶尔延迟',
      status: 'DONE',
      adminReply: '已在 11.14 版本优化上传轮询节奏',
    }],
  })
  await store.loadFeedbacks()
  const html = await renderToString(createSSRApp(FeedbackPanel))
  assert.ok(html.includes('上传进度偶尔延迟'))
  assert.ok(html.includes('缺陷反馈'))
  assert.ok(html.includes('管理员答复：'))
  assert.ok(html.includes('已在 11.14 版本优化上传轮询节奏'))
  assert.ok(html.includes('修改回复'))

  let statusCall = null
  adminApi.setFeedbackStatus = async (id, status, reply) => {
    statusCall = { id, status, reply }
    return true
  }
  const ok = await store.changeFeedbackStatus(5, 'DONE', '感谢反馈，已解决')
  assert.equal(ok, true)
  assert.deepEqual(statusCall, { id: 5, status: 'DONE', reply: '感谢反馈，已解决' })
})

test('今天窗口将 days=1 传给所有统计接口，并显示正确窗口标签', async () => {
  const calls = []
  adminApi.usageSummary = async days => { calls.push(['summary', days]); return { total_tokens: 120, call_count: 2 } }
  adminApi.usageDaily = async days => { calls.push(['daily', days]); return [] }
  adminApi.usageByUser = async days => { calls.push(['by-user', days]); return [] }
  await useAdminStore().loadUsage(1)
  assert.equal(useAdminStore().usageDays, 1)
  assert.deepEqual(calls, [['summary', 1], ['daily', 1], ['by-user', 1]])
  const html = await renderToString(createSSRApp(UsageBoard))
  assert.match(html, /<select[^>]*value="1"/)
  assert.match(html, /<option value="1"[^>]*>今天<\/option>/)
  assert.ok(html.includes('今天从零点开始统计'))
  assert.ok(html.includes('120'))
})
