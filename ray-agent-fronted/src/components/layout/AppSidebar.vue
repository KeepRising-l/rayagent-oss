<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'

import KbDocsPanel from '@/components/kb/KbDocsPanel.vue'
import SessionList from '@/components/session/SessionList.vue'
import RayBrandMark from '@/components/ui/RayBrandMark.vue'
import RayButton from '@/components/ui/RayButton.vue'
import RayIcon from '@/components/ui/RayIcon.vue'
import { modeByRouteName } from '@/constants/modes'
import UserAvatar from '@/components/ui/UserAvatar.vue'
import { toast } from '@/composables/useToast'
import { useAuthStore } from '@/stores/auth'
import { useChatStore } from '@/stores/chat'
import { useKbStore } from '@/stores/kb'
import { useSessionStore } from '@/stores/session'
import { useUiStore } from '@/stores/ui'

/**
 * 侧边栏：内容由当前模式决定
 *
 *   智能问答  → 新会话 + 会话列表
 *   知识库问答 → [新会话 | 发起面试] + [会话 | 文档] 切换 + 会话列表下方的「面试记录」区
 *
 * ⚠️ 「模拟面试」不再是模式：它是知识库模式下的一个应用场景 —— 会话说到底是一条
 * 作用域锁定单篇文档的 kb 会话（application_type=interview）。所以这里没有独立的
 * 面试模式分支，面试入口只是知识库模式里的第二个主按钮。
 *
 * 原来的「对话 / 知识库 / 模拟面试」三项导航已删除：模式切换上移到右上角按钮，
 * 侧边栏不再承担导航职责，只呈现"当前模式里我有哪些东西"。
 *
 * 底部账号区：整块用户卡片是点击触发器，点开才出现「设置 / 退出」下拉菜单，
 * 不再把两个文字按钮平铺在卡片下方——少两行常驻控件，界面更干净。
 * 管理员使用独立的 AdminLayout，不挂载此聊天侧栏。
 */
const emit = defineEmits(['logout'])

const ui = useUiStore()
const auth = useAuthStore()
const route = useRoute()
const router = useRouter()
const kb = useKbStore()
const session = useSessionStore()

const confirmingLogout = ref(false)
let confirmTimer = null

/** 账号下拉菜单 */
const menuOpen = ref(false)
const userWrapRef = ref(null)

function closeMenu() {
  menuOpen.value = false
}

function onDocumentClick(event) {
  if (!menuOpen.value) return
  if (userWrapRef.value && !userWrapRef.value.contains(event.target)) closeMenu()
}

function onKeydown(event) {
  if (event.key === 'Escape') closeMenu()
}

onMounted(() => {
  document.addEventListener('click', onDocumentClick)
  document.addEventListener('keydown', onKeydown)
})

/** 退出登录：第一次点击进入确认态，3 秒内再点才真的退出（避免误触） */
function onLogoutClick() {
  if (!confirmingLogout.value) {
    confirmingLogout.value = true
    clearTimeout(confirmTimer)
    confirmTimer = setTimeout(() => (confirmingLogout.value = false), 3000)
    toast.info('再点一次确认退出登录')
    return
  }
  clearTimeout(confirmTimer)
  confirmingLogout.value = false
  closeMenu()
  emit('logout')
}

onBeforeUnmount(() => {
  clearTimeout(confirmTimer)
  document.removeEventListener('click', onDocumentClick)
  document.removeEventListener('keydown', onKeydown)
})

const mode = computed(() => modeByRouteName(route.name) || null)
const modeId = computed(() => mode.value?.id || 'agent')

/** 两个模式都有会话列表（面试会话也是 kb 会话，归在知识库列表里） */
const showSessions = computed(() => modeId.value === 'agent' || modeId.value === 'kb')
const showKbTabs = computed(() => modeId.value === 'kb')
const showDocs = computed(() => showKbTabs.value && ui.kbSidebarTab === 'docs')

const kbTab = computed({
  get: () => ui.kbSidebarTab,
  set: (value) => ui.setKbSidebarTab(value),
})

/** 会话列表按模式过滤在 session store 里做（setModeFilter），这里不需要再传 props */

async function onNewSession() {
  ui.dismissWelcomeCards()
  // 即使仍在无编号的/chat页，也要创建独立草稿，保留旧会话后台请求。
  useChatStore().reset()
  // 新建时不带 sessionId，ChatView 收到首条消息后会把新会话 ID 写回路由
  ui.closeSidebarOnMobile()
  router.push({ name: mode.value?.routeName || 'chat' })
}

// 点菜单里的「设置 / 管理端」会跳走，菜单不该停在下一页面上；窄屏同时自动收起抽屉
watch(
  () => route.fullPath,
  () => {
    closeMenu()
    ui.closeSidebarOnMobile()
  },
)
</script>

<template>
  <aside class="sidebar" :class="{ glass: ui.background, 'is-dark': ui.isDark, 'is-light': !ui.isDark }">
    <header class="sidebar-header">
      <RayBrandMark size="sm" />
      <!-- 窄屏侧栏覆盖顶栏折叠按钮，只有这一处入口能点：单独放一个收起按钮；
           宽屏时隐藏（折叠靠顶栏菜单按钮）。 -->
      <button
        class="sidebar-close"
        type="button"
        aria-label="收起侧边栏"
        title="收起侧边栏"
        @click="ui.toggleSidebar()"
      >
        <RayIcon name="close" :size="15" />
      </button>
    </header>

    <div class="main-actions">
      <RayButton class="main-action" variant="brand" block @click="onNewSession">
        <RayIcon name="plus" :size="16" /> 新会话
      </RayButton>
      <RayButton class="main-action" variant="ghost" block @click="router.push({ name: 'wiki' })">
        📚 自进化 Wiki & 复盘
      </RayButton>
    </div>

    <!-- 知识库模式：会话 / 文档 二选一，避免窄栏里两列都塞满 -->
    <div v-if="showKbTabs" class="tabs" role="tablist" aria-label="侧边栏内容">
      <button
        class="tab"
        type="button"
        role="tab"
        :aria-selected="kbTab === 'sessions'"
        :class="{ active: kbTab === 'sessions' }"
        @click="kbTab = 'sessions'"
      >
        会话
      </button>
      <button
        class="tab"
        type="button"
        role="tab"
        :aria-selected="kbTab === 'docs'"
        :class="{ active: kbTab === 'docs' }"
        @click="kbTab = 'docs'"
      >
        文档
      </button>
    </div>

    <div class="sidebar-body">
      <!-- 会话按模式过滤在 session store 的 modeFilter 里做，SessionList 无需感知模式。
           用 v-show 保活 SessionList：在 /chat 与 /kb（默认显示文档 tab）之间切换时不再反复销毁重建整棵会话列表 DOM -->
      <SessionList v-show="showSessions && (!showKbTabs || kbTab === 'sessions')" />
      <KbDocsPanel v-if="showDocs" />
    </div>

    <footer class="sidebar-foot">
      <div ref="userWrapRef" class="user-wrap">
        <!-- 整块卡片即点击触发区域 -->
        <button
          class="user-card"
          type="button"
          aria-haspopup="menu"
          :aria-expanded="menuOpen ? 'true' : 'false'"
          aria-label="账号菜单"
          @click="menuOpen = !menuOpen"
        >
          <UserAvatar aria-hidden="true" />
          <span class="user-meta">
            <span class="user-name">{{ auth.displayName }}</span>
            <span class="user-role">{{ auth.isAdmin ? '管理员' : '普通用户' }}</span>
          </span>
          <span class="caret" :class="{ up: menuOpen }" aria-hidden="true">
            <RayIcon name="chevron-down" :size="14" />
          </span>
        </button>

        <Transition name="pop">
          <div v-if="menuOpen" class="user-menu" role="menu" aria-label="账号操作">
            <RouterLink class="menu-item" role="menuitem" :to="{ name: 'settings' }">
              <RayIcon name="settings" :size="15" /> 设置
            </RouterLink>
            <button class="menu-item danger" type="button" role="menuitem" @click="onLogoutClick">
              <RayIcon name="power" :size="15" /> {{ confirmingLogout ? '确认退出？' : '退出' }}
            </button>
          </div>
        </Transition>
      </div>
    </footer>
  </aside>
</template>

<style scoped>
.sidebar {
  display: flex;
  flex-direction: column;
  gap: 10px;
  height: 100%;
  padding: 14px 12px max(14px, env(safe-area-inset-bottom));
  background: var(--sidebar-bg);
  border-right: 1px solid var(--border);
  overflow: hidden;
}

.sidebar.glass {
  background: var(--glass-bg-strong);
  border-right-color: var(--glass-border);
  -webkit-backdrop-filter: blur(var(--glass-blur)) saturate(var(--glass-saturate));
  backdrop-filter: blur(var(--glass-blur)) saturate(var(--glass-saturate));
}

.sidebar-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex: none;
}

/* 窄屏「收起」按钮：默认隐藏，仅在侧栏变成覆盖抽屉的断点显示 */
.sidebar-close {
  display: none;
  width: 28px;
  height: 28px;
  flex: none;
  align-items: center;
  justify-content: center;
  border-radius: var(--radius-sm);
  color: var(--text-dim);
}

.sidebar-close:hover {
  background: var(--hover);
  color: var(--text);
}

@media (max-width: 860px) {
  .sidebar-close {
    display: inline-flex;
  }
}

.main-action {
  flex: none;
  justify-content: flex-start;
  gap: 10px;
  height: 38px;
  border-radius: var(--radius-md) !important;
  font-size: 13.5px;
  font-weight: 600;
  padding: 0 14px;
  transition: all var(--fast);
}

.sidebar.is-light .main-action.brand {
  background: #ffffff;
  border-color: var(--border-2);
  color: var(--text);
  box-shadow: var(--shadow-lv1);
}

.sidebar.is-light .main-action.brand:hover {
  background: var(--bg-2);
  border-color: color-mix(in srgb, var(--accent) 42%, var(--border-2));
  color: var(--accent);
}

.sidebar.is-dark .main-action.brand {
  background: #1a2134;
  border-color: rgba(148, 163, 184, 0.16);
  color: var(--text);
}

.sidebar.is-dark .main-action.brand:hover {
  background: #232c44;
  border-color: rgba(125, 162, 248, 0.34);
  color: #ffffff;
}

.main-action:hover {
  transform: translateY(-1px);
  box-shadow: var(--shadow-lv1);
}

/* ── 主操作区：知识库模式下两个按钮竖排 ── */
.main-actions {
  flex: none;
  display: grid;
  gap: 8px;
}

/* ── 会话 | 文档 小切换 ── */
.tabs {
  flex: none;
  display: grid;
  grid-template-columns: repeat(2, 1fr);
  gap: 3px;
  padding: 3px;
  border-radius: var(--radius-md);
  background: var(--hover);
}

.tab {
  height: 26px;
  border-radius: var(--radius-sm);
  font-size: 12px;
  /* 三档之后每格更窄：「面试记录」不能折成两行把 26px 高度撑破 */
  white-space: nowrap;
  color: var(--text-muted);
  transition: background var(--fast), color var(--fast);
}

.tab:hover {
  color: var(--text);
}

.tab.active {
  background: var(--input-bg);
  color: var(--accent);
  font-weight: 650;
  box-shadow: var(--shadow-lv1);
}

.sidebar-body {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
  border-top: 1px solid var(--border);
  padding-top: 10px;
  overflow: hidden;
}

/* ── 底部账号区 ── */
.sidebar-foot {
  flex: none;
  border-top: 1px solid var(--border);
  padding-top: 9px;
}

/* 菜单绝对定位的参照物 */
.user-wrap {
  position: relative;
}

.user-card {
  width: 100%;
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 6px 10px;
  border-radius: var(--radius-pill);
  background: var(--bg-2);
  border: 1px solid var(--border);
  text-align: left;
  transition: all var(--fast);
}

.user-card:hover {
  background: var(--bg-3);
  border-color: var(--border-2);
}

.avatar {
  width: 28px;
  height: 28px;
  flex: none;
  border-radius: 50%;
  display: grid;
  place-items: center;
  font-size: 12px;
  font-weight: 700;
  color: var(--accent-contrast);
  background: var(--accent);
}

/* 预设渐变头像：底色自带颜色，字母用深色压住浅渐变 */
.avatar.preset {
  color: rgba(40, 45, 54, 0.82);
  font-weight: 650;
  box-shadow: inset 0 0 0 1px rgba(255, 255, 255, 0.5);
}

.user-meta {
  display: grid;
  min-width: 0;
}

.user-name {
  font-size: 13px;
  font-weight: 600;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.user-role {
  font-size: 11px;
  color: var(--text-dim);
}

/* 箭头靠右：菜单在卡片上方展开，用它提示可点 */
.caret {
  flex: none;
  margin-left: auto;
  display: inline-grid;
  place-items: center;
  color: var(--text-dim);
  transition: transform var(--fast);
}

.caret.up {
  transform: rotate(180deg);
}

/* ── 账号下拉菜单（向上展开，因为卡片钉在底部） ── */
.user-menu {
  position: absolute;
  left: 0;
  right: 0;
  bottom: calc(100% + 6px);
  z-index: var(--z-dropdown);
  display: grid;
  gap: 2px;
  padding: 5px;
  border-radius: var(--radius-md);
  background: var(--glass-bg-strong);
  border: 1px solid var(--glass-border);
  box-shadow: var(--shadow-lv2);
  -webkit-backdrop-filter: blur(var(--glass-blur)) saturate(var(--glass-saturate));
  backdrop-filter: blur(var(--glass-blur)) saturate(var(--glass-saturate));
}

.menu-item {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
  padding: 8px 9px;
  border-radius: var(--radius-sm);
  font-size: 13px;
  color: var(--text-muted);
  text-align: left;
  transition: background var(--fast), color var(--fast);
}

.menu-item:hover {
  background: var(--hover);
  color: var(--text);
}

.menu-item.danger:hover {
  color: var(--danger);
}

.pop-enter-active,
.pop-leave-active {
  transition: opacity var(--fast), transform var(--fast);
}

.pop-enter-from,
.pop-leave-to {
  opacity: 0;
  transform: translateY(6px) scale(0.98);
}
</style>
