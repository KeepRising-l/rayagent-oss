import { createRouter, createWebHistory } from 'vue-router'

import { onUnauthorized } from '@/api/http'
import { useAuthStore } from '@/stores/auth'
import { useUiStore } from '@/stores/ui'
import { toast } from '@/composables/useToast'

/**
 * 路由表
 *
 * ⚠️ 顶层路径必须与后端 cn.ray.config.SpaForwardController 的白名单保持一致，
 * 否则 history 模式下直接刷新会 404。
 */
const routes = [
  {
    path: '/',
    name: 'landing',
    component: () => import('@/views/LandingView.vue'),
    meta: { guestOnly: true, title: '首页' },
  },
  {
    path: '/login',
    name: 'login',
    component: () => import('@/views/auth/LoginView.vue'),
    meta: { guestOnly: true, title: '登录' },
  },
  {
    path: '/register',
    name: 'register',
    component: () => import('@/views/auth/RegisterView.vue'),
    meta: { guestOnly: true, title: '注册' },
  },
  {
    path: '/forgot',
    name: 'forgot',
    component: () => import('@/views/auth/ForgotView.vue'),
    meta: { guestOnly: true, title: '重置密码' },
  },
  {
    path: '/admin',
    component: () => import('@/layouts/AdminLayout.vue'),
    meta: { requiresAuth: true, requiresAdmin: true, title: '管理端' },
    children: [
      {
        path: '',
        name: 'admin',
        component: () => import('@/views/AdminView.vue'),
      },
    ],
  },
  {
    path: '/',
    component: () => import('@/layouts/AppLayout.vue'),
    children: [
      {
        // 模式由路由决定：chat → 智能问答，kb → 知识库问答。
        // meta.chatMode 既传给后端 /api/chat/stream，也决定侧边栏显示哪一套内容。
        path: 'chat/:sessionId?',
        name: 'chat',
        component: () => import('@/views/ChatView.vue'),
        meta: { requiresAuth: true, title: '对话', chatMode: 'agent' },
      },
      {
        // /kb 现在是「知识库问答」对话页；文档管理已挪进侧边栏的「文档」页签。
        // 模拟面试也走这里 —— 它是一条作用域为单篇文档的 kb 会话。
        path: 'kb/:sessionId?',
        name: 'kb',
        component: () => import('@/views/ChatView.vue'),
        meta: { requiresAuth: true, title: '知识库问答', chatMode: 'kb' },
      },
      {
        // 模拟面试不再是独立模式：旧的 /interview 入口重定向到知识库问答，
        // 面试记录与「发起面试」都在知识库侧边栏里。
        // name 保留为 'interview' 是因为面试报告页的「返回」按钮指向它。
        path: 'interview',
        name: 'interview',
        redirect: { name: 'kb' },
      },
      {
        path: 'interview/report/:id',
        name: 'interview-report',
        component: () => import('@/views/InterviewReportView.vue'),
        meta: { requiresAuth: true, title: '面试报告' },
      },
      {
        path: 'wiki',
        name: 'wiki',
        component: () => import('@/views/WikiView.vue'),
        meta: { requiresAuth: true, title: '自进化 Wiki 与复盘' },
      },
      {
        path: 'settings',
        name: 'settings',
        component: () => import('@/views/SettingsView.vue'),
        meta: { requiresAuth: true, title: '设置' },
      },
    ],
  },
  {
    path: '/:pathMatch(.*)*',
    name: 'not-found',
    component: () => import('@/views/NotFoundView.vue'),
  },
]

const router = createRouter({
  history: createWebHistory(),
  routes,
  scrollBehavior: () => ({ top: 0 }),
})

router.beforeEach(async (to) => {
  const auth = useAuthStore()
  // 首次进入先校验令牌，避免"看着像已登录"却每个接口都 401
  if (!auth.ready) {
    await auth.bootstrap()
  }

  if (to.meta.requiresAuth && !auth.isLoggedIn) {
    return { name: 'login', query: to.fullPath === '/' ? {} : { redirect: to.fullPath } }
  }
  if (to.meta.guestOnly && auth.isLoggedIn) {
    return { name: auth.isAdmin ? 'admin' : 'chat' }
  }
  // 管理员只有管理工作区；旧书签、登录 redirect、浏览器后退都遵循同一入口。
  if (auth.isLoggedIn && auth.isAdmin && to.meta.requiresAuth && !to.meta.requiresAdmin) {
    return { name: 'admin', replace: true }
  }
  if (to.meta.requiresAdmin && !auth.isAdmin) {
    toast.error('需要管理员权限')
    return { name: 'chat' }
  }
  // 人设模式默认停用：手动访问 /persona 时安全回落到对话页（可通过 VITE_ENABLE_PERSONA=true 显式开启）
  if (to.name === 'persona' && import.meta.env?.VITE_ENABLE_PERSONA !== 'true') {
    return { name: 'chat', replace: true }
  }
  return true
})

router.afterEach((to, from, failure) => {
  if (failure) return
  useUiStore().recordNavigation(to.meta.requiresAuth ? to.fullPath : '')
  const base = 'RayAgent'
  document.title = to.meta?.title ? `${to.meta.title} · ${base}` : base
})

/**
 * 令牌失效统一处理：清登录态 + 回登录页并记住来源
 * （在 api 层回调，避免每个请求各自处理）
 */
onUnauthorized((message) => {
  const auth = useAuthStore()
  if (!auth.isLoggedIn) return
  auth.reset()
  toast.warning(message || '登录已过期，请重新登录')
  const current = router.currentRoute.value
  if (current.name !== 'login') {
    router.replace({ name: 'login', query: { redirect: current.fullPath } })
  }
})

export default router
