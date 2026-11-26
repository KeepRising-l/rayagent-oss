import { defineStore } from 'pinia'
import { rememberNavigation, workspaceReturnTarget } from '@/utils/navigation'

const THEME_KEY = 'ray.theme'
const BG_KEY = 'ray.bg'
const SIDEBAR_KEY = 'ray.sidebar'
const LAST_ROUTE_KEY = 'ray.lastRoute'
const FAST_REPLY_KEY = 'ray.fastReply'
const MOBILE_MEDIA = '(max-width: 860px)'

function isMobileViewport() {
  return typeof window !== 'undefined' && Boolean(window.matchMedia?.(MOBILE_MEDIA).matches)
}

function initialSidebarOpen() {
  if (isMobileViewport()) return false
  return localStorage.getItem(SIDEBAR_KEY) !== 'closed'
}

/** 支持 ?theme=dark|light 直接预览指定主题（演示 / 截图 / 答辩用），不写入本地 */
function initialTheme() {
  try {
    const fromUrl = new URLSearchParams(window.location.search).get('theme')
    if (fromUrl === 'dark' || fromUrl === 'light') return fromUrl
  } catch {
    /* 忽略 */
  }
  return localStorage.getItem(THEME_KEY) === 'dark' ? 'dark' : 'light'
}

/**
 * 每个模式最近停留的路径
 *
 * 需求是「切模式＝切到该模式自己最近的一次会话，切回来还能接着聊」，
 * 所以按模式记住完整路径（含 sessionId），切模式时优先回到这里。
 */
function readLastRoutes() {
  try {
    const raw = localStorage.getItem(LAST_ROUTE_KEY)
    return raw ? JSON.parse(raw) || {} : {}
  } catch {
    return {}
  }
}

/**
 * 界面壳层状态：深浅色主题 / 动态视频背景 / 侧边栏折叠
 *
 * 主题写入 <html data-theme>，与 tokens.css 的两套变量对应；
 * localStorage 的 key 与 index.html 首屏内联脚本保持一致，避免闪烁。
 */
export const useUiStore = defineStore('ui', {
  state: () => ({
    theme: initialTheme(),
    fastReply: localStorage.getItem(FAST_REPLY_KEY) !== 'false',
    // 动态背景默认关闭（主人要求：静态为主，用户手动开启）
    background: localStorage.getItem(BG_KEY) === 'true',
    sidebarOpen: initialSidebarOpen(),
    /** { [modeId]: 完整路径 }，用于"切模式回到该模式上次的位置" */
    lastRoutes: readLastRoutes(),
    /** 知识库模式侧边栏的 会话 | 文档 切换；默认文档——这个模式的核心对象就是知识库 */
    kbSidebarTab: 'docs',
    welcomeCardsUser: null,
    showWelcomeCards: false,
    welcomeSeenUsers: {},
    navigationTrail: [],
  }),

  getters: {
    isDark: (state) => state.theme === 'dark',
  },

  actions: {
    recordNavigation(path) {
      this.navigationTrail = rememberNavigation(this.navigationTrail, path)
    },

    returnTarget(path, reportSessionId) {
      return workspaceReturnTarget(this.navigationTrail, path, reportSessionId)
    },

    /** 每个账号在本浏览器只展示一次；存储不可用时至少在本次运行内记住。 */
    offerWelcomeCards(userId) {
      if (userId == null) return
      const owner = String(userId)
      if (this.welcomeCardsUser === owner) return
      this.welcomeCardsUser = owner
      const key = `ray.welcomeCards.v1.${owner}`
      let seen = Boolean(this.welcomeSeenUsers[owner])
      try { seen ||= localStorage.getItem(key) === 'shown' } catch { /* 本次内存状态兜底 */ }
      this.showWelcomeCards = !seen
      this.welcomeSeenUsers[owner] = true
      try { localStorage.setItem(key, 'shown') } catch { /* 本次内存状态兜底 */ }
    },

    dismissWelcomeCards() {
      this.showWelcomeCards = false
    },

    setFastReply(enabled) {
      this.fastReply = Boolean(enabled)
      localStorage.setItem(FAST_REPLY_KEY, String(this.fastReply))
    },

    applyTheme() {
      document.documentElement.setAttribute('data-theme', this.theme)
      this.syncThemeColor()
    },

    /**
     * 浏览器顶栏（地址栏/状态栏）颜色跟随应用主题，而不是系统偏好。
     * 之前 meta theme-color 按 prefers-color-scheme 配置：手机系统深色 + 应用浅色时，
     * 移动端浏览器顶部会出现一块黑色，看起来像页面坏了。
     */
    syncThemeColor() {
      try {
        const meta = document.querySelector('meta[name="theme-color"]')
        if (meta) meta.setAttribute('content', this.theme === 'dark' ? '#191816' : '#faf9f5')
      } catch (e) { /* 老浏览器忽略 */ }
    },

    toggleTheme() {
      this.theme = this.theme === 'dark' ? 'light' : 'dark'
      localStorage.setItem(THEME_KEY, this.theme)
      this.applyTheme()
    },

    toggleBackground() {
      this.background = !this.background
      localStorage.setItem(BG_KEY, String(this.background))
    },

    toggleSidebar() {
      this.sidebarOpen = !this.sidebarOpen
      if (!isMobileViewport()) {
        localStorage.setItem(SIDEBAR_KEY, this.sidebarOpen ? 'open' : 'closed')
      }
    },

    closeSidebar() {
      if (!this.sidebarOpen) return
      this.sidebarOpen = false
      if (!isMobileViewport()) {
        localStorage.setItem(SIDEBAR_KEY, 'closed')
      }
    },

    /** 窄屏抽屉在点击空白或跳转会话/页面后自动收起，不污染桌面端记忆的常驻开关 */
    closeSidebarOnMobile() {
      if (this.sidebarOpen && isMobileViewport()) {
        this.sidebarOpen = false
      }
    },

    /** 记录某个模式最近停留的路径（AppLayout 在路由变化时调用） */
    rememberRoute(modeId, fullPath) {
      if (!modeId || !fullPath) return
      if (this.lastRoutes[modeId] === fullPath) return
      this.lastRoutes = { ...this.lastRoutes, [modeId]: fullPath }
      try {
        localStorage.setItem(LAST_ROUTE_KEY, JSON.stringify(this.lastRoutes))
      } catch {
        /* 隐私模式下忽略 */
      }
    },

    /** 该模式上次的路径；没有则用调用方给的兜底路径 */
    routeForMode(modeId, fallback) {
      return this.lastRoutes[modeId] || fallback
    },

    setKbSidebarTab(tab) {
      if (tab === 'sessions' || tab === 'docs') this.kbSidebarTab = tab
    },
  },
})
