<script setup>
import { computed, onBeforeUnmount, onMounted, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'

import AppSidebar from '@/components/layout/AppSidebar.vue'
import ModeSwitcher from '@/components/layout/ModeSwitcher.vue'
import ConfirmDialog from '@/components/kb/ConfirmDialog.vue'
import ChunkViewer from '@/components/kb/ChunkViewer.vue'
import RayIcon from '@/components/ui/RayIcon.vue'
import { modeByRouteName } from '@/constants/modes'
import { isDocumentScope } from '@/utils/scopeLabel'
import { buildSessionExportFilename, buildSessionMarkdown, downloadMarkdownFile } from '@/utils/exportChat'
import { toast } from '@/composables/useToast'
import { useAuthStore } from '@/stores/auth'
import { useAssistantStore } from '@/stores/assistant'
import { useChatStore } from '@/stores/chat'
import { useKbStore } from '@/stores/kb'
import { useSessionStore } from '@/stores/session'
import { useUiStore } from '@/stores/ui'
import { useInterviewStore } from '@/stores/interview'
import darkCornerBg from '@/assets/dark-corner-glow.jpg'
import lightCornerBg from '@/assets/light-corner-glow.jpg'

/**
 * 应用壳层：侧边栏 + 顶栏 + 内容区
 *
 * 本次重构的三件事：
 *  1. 侧边栏不再有「对话/知识库/模拟面试」导航，改为**跟着当前模式变**（内容在 AppSidebar 里）；
 *  2. 模式切换收进右上角一个可点开的小按钮（ModeSwitcher），模式与路由一一对应；
 *  3. 分片抽屉（ChunkViewer）提升为全局组件：引用卡片只写定位信息，抽屉在这里按需加载，
 *     从而取消原来"跳转到知识库页再展开"的跨页跳转（也顺手消掉了那个跨页竞态）。
 */
const ui = useUiStore()
const auth = useAuthStore()
const assistant = useAssistantStore()
watch(() => auth.user?.userId, () => {
  assistant.reset()
  if (auth.user?.userId) assistant.load()
}, { immediate: true })
const route = useRoute()
const router = useRouter()
const chat = useChatStore()
const kb = useKbStore()
const session = useSessionStore()
const interview = useInterviewStore()

function goBack() {
  const reportSessionId = route.name === 'interview-report' && String(interview.detail?.id) === String(route.params.id)
    ? interview.detail?.sessionId : null
  router.replace(ui.returnTarget(route.fullPath, reportSessionId))
}

/** 当前路由属于哪个模式；admin/settings/report 这类页面没有模式 */
const currentMode = computed(() => modeByRouteName(route.name))
const isKbMode = computed(() => currentMode.value?.id === 'kb')
/**
 * 单文档作用域（面试/精读）：作用域在会话存续期内不可更改，
 * 下拉里既没有这个选项、也不该让用户以为能改 —— 界面上单独标明并禁用。
 */
const isDocScope = computed(() => isDocumentScope(chat.scopeTag))
const docScopeLabel = computed(() => {
  if (!isDocScope.value) return '单篇文档'
  const id = String(chat.scopeTag || '').replace(/^document:/, '').trim()
  const doc = kb.docs.find((d) => String(d.id) === id)
  const title = doc?.title || doc?.fileName || ''
  return title ? `《${title}》` : `文档 #${id}`
})
const isInterviewSession = computed(() => {
  const sid = route.params.sessionId
  if (!sid) return false
  const found = session.items.find((s) => String(s.id) === String(sid))
  return String(found?.applicationType || '').toLowerCase() === 'interview'
})
/**
 * 已有会话的检索作用域在建会话时落库，/api/chat/stream 不接收客户端 scopeTag，
 * 在已有会话里切换下拉并不会改变实际检索范围 —— 因此只允许在新会话页选择作用域。
 */
const scopeLocked = computed(() => Boolean(route.params.sessionId))
/** 非模式页面（设置/管理端/面试报告）才显示标题，模式页面靠右上角按钮表达身份，界面更干净 */
const pageTitle = computed(() => (currentMode.value ? '' : route.meta?.title || ''))

// 会话列表按模式过滤：智能问答与知识库问答的会话互不打扰
watch(
  () => currentMode.value?.id,
  (id) => {
    session.setModeFilter(id === 'kb' ? 'kb' : 'agent')
  },
  { immediate: true },
)

// 记住每个模式最近停留的路径，切模式时回到该模式上次的位置（含 sessionId）
watch(
  () => route.fullPath,
  () => {
    if (currentMode.value) ui.rememberRoute(currentMode.value.id, route.fullPath)
  },
  { immediate: true },
)

// 分片抽屉：定位信息一变就加载对应文档的分片（抽屉可见时才请求）
watch(
  () => kb.activeDoc?.id,
  (id, previous) => {
    if (!id || id === previous) return
    kb.openChunks(id, kb.activeChunkId, kb.highlightText)
  },
  { immediate: true },
)

// 知识库模式需要作用域标签；切过去时补拉一次，避免从 /chat 直接进 /kb 时下拉是空的
onMounted(() => {
  if (isKbMode.value) chat.loadScopeTags()
})
watch(isKbMode, (value) => {
  if (value) chat.loadScopeTags()
})

async function onLogout() {
  await auth.logout()
  router.replace({ name: 'login' })
}

// 窄屏侧栏是覆盖式抽屉：Escape 收起，给键盘用户第二个出口（宽屏是常驻侧栏，不响应）
function onKeydown(event) {
  if (event.key === 'Escape') {
    ui.closeSidebarOnMobile()
  }
}

const canExportChat = computed(() =>
  ['agent', 'kb', 'doc'].includes(currentMode.value?.id) && chat.messages.length > 0,
)

/** 是否处于空会话欢迎页：深色模式下展示居中淡入插画，进入对话或其他页面后自动退居「右隅微光」 */
const isWelcomeStage = computed(() =>
  ['agent', 'kb'].includes(currentMode.value?.id) && chat.messages.length === 0 && !chat.loadingHistory,
)

function exportCurrentChat() {
  if (!chat.messages.length) return
  const sid = route.params.sessionId
  const currentSession = sid ? session.items.find((s) => String(s.id) === String(sid)) : null
  const title = currentSession?.title || currentMode.value?.label || 'RayAgent 对话记录'
  const mode = currentMode.value?.id || 'agent'
  const md = buildSessionMarkdown({ title, mode, messages: chat.messages })
  const filename = buildSessionExportFilename({ title, mode })
  if (downloadMarkdownFile(filename, md)) {
    toast.success('对话 Markdown 已开始下载')
  }
}

onMounted(() => document.addEventListener('keydown', onKeydown))
onBeforeUnmount(() => document.removeEventListener('keydown', onKeydown))
</script>

<template>
  <div class="app-shell" :class="{ 'sidebar-collapsed': !ui.sidebarOpen }">
    <!-- 布局由外层 wrapper 负责（宽度/收起动画），AppSidebar 只负责内容 -->
    <div class="sidebar-wrap">
      <AppSidebar @logout="onLogout" />
    </div>

    <!-- 窄屏抽屉遮罩：点击右侧空白区域自动收回左侧会话栏 -->
    <div
      class="sidebar-backdrop"
      aria-hidden="true"
      @click="ui.closeSidebar()"
    />

    <main class="workspace">
      <!-- 昼夜双生「右隅微光」淡入插画壁纸层：浅色午后暖纸水彩 / 深色子夜星海，欢迎页居中淡入，对话页退居右下角羽化 -->
      <div
        v-if="!ui.background"
        class="corner-glow-backdrop"
        :class="{ 'is-welcome': isWelcomeStage, 'is-dark': ui.isDark, 'is-light': !ui.isDark }"
        aria-hidden="true"
      >
        <img class="corner-glow-art" :src="ui.isDark ? darkCornerBg : lightCornerBg" alt="" />
        <div class="corner-glow-veil"></div>
      </div>

      <header class="topbar" :class="{ glass: ui.background }">
        <div class="topbar-left">
          <!-- 折叠按钮放顶栏：侧边栏收起后自身不可见，放在里面就再也点不开了 -->
          <button
            class="icon-btn"
            type="button"
            :aria-label="ui.sidebarOpen ? '收起侧边栏' : '展开侧边栏'"
            :aria-expanded="ui.sidebarOpen"
            aria-controls="app-sidebar"
            @click="ui.toggleSidebar()"
          >
            <RayIcon name="menu" :size="17" />
          </button>
          <button v-if="pageTitle" class="back-btn" type="button" aria-label="返回" @click="goBack">
            <RayIcon name="arrow-left" :size="16" />
            <span class="back-label">返回</span>
          </button>
          <h1 v-if="pageTitle" class="page-title">{{ pageTitle }}</h1>

          <!-- 知识库模式的检索作用域：只有这个模式才需要，所以只在这里出现 -->
          <div v-if="isKbMode" class="scope-group">
            <label class="scope">
              <span class="sr-only">检索作用域</span>
              <select
                class="scope-select"
                :value="chat.scopeTag"
                :disabled="isInterviewSession || scopeLocked"
                :title="scopeLocked ? '作用域在会话创建时确定；如需更换请新建会话' : '检索作用域'"
                @change="chat.setScopeTag($event.target.value)"
              >
                <option v-if="isDocScope" :value="chat.scopeTag">作用域：{{ docScopeLabel }}</option>
                <option value="ALL">作用域：全库</option>
                <option v-for="tag in chat.tags" :key="tag.tag || tag.group" :value="tag.tag || tag.group">
                  作用域：{{ tag.tag || tag.group }}
                </option>
              </select>
            </label>
            <button
              v-if="isDocScope && !isInterviewSession && !scopeLocked"
              type="button"
              class="scope-clear-btn"
              title="退出单篇文档锁定，恢复全库检索"
              @click="chat.setScopeTag('ALL')"
            >
              × 全库
            </button>
          </div>
        </div>

        <div class="topbar-actions">
          <button
            v-if="canExportChat"
            class="chip"
            type="button"
            title="导出当前对话为 Markdown"
            aria-label="导出当前对话为 Markdown"
            @click="exportCurrentChat"
          >
            <RayIcon name="download" :size="13" />
            <span class="chip-label">导出对话</span>
          </button>
          <!-- 主题切换：设置页的「外观」卡片已删，深浅色直接在这里换 -->
          <button
            class="chip"
            type="button"
            :title="ui.isDark ? '切换到浅色' : '切换到深色'"
            :aria-label="ui.isDark ? '切换到浅色' : '切换到深色'"
            @click="ui.toggleTheme()"
          >
            <RayIcon :name="ui.isDark ? 'sun' : 'moon'" :size="13" />
            <span class="chip-label">{{ ui.isDark ? '浅色' : '深色' }}</span>
          </button>
          <!-- 动态背景快捷开关：与主题切换并列在顶栏，设置页不再重复放 -->
          <button
            class="chip"
            type="button"
            :title="ui.background ? '关闭动态背景' : '开启动态背景'"
            :aria-label="ui.background ? '关闭动态背景' : '开启动态背景'"
            @click="ui.toggleBackground()"
          >
            <RayIcon :name="ui.background ? 'play' : 'square'" :size="13" />
            <span class="chip-label">背景</span>
          </button>
          <ModeSwitcher />
        </div>
      </header>

      <div class="workspace-body">
        <RouterView />
      </div>
    </main>

    <!-- 全局分片抽屉：任何页面点引用卡片都从右侧滑出，不跳页 -->
    <ChunkViewer
      v-if="kb.activeDoc"
      :doc="kb.activeDoc"
      :chunks="kb.chunks"
      :loading="kb.chunksLoading"
      :error="kb.chunkError"
      :active-chunk-id="kb.activeChunkId"
      :highlight-text="kb.highlightText"
      :nonce="kb._chunkNonce"
      @close="kb.closeChunks()"
      @retry="kb.openChunks(kb.activeDoc.id, kb.activeChunkId, kb.highlightText)"
    />

    <!-- 全局确认框宿主：askConfirm() 依赖它渲染并 resolve，
         必须挂在不会随页面切换销毁的壳层，否则删除/覆盖上传会静默挂起 -->
    <ConfirmDialog />
  </div>
</template>

<style scoped>
.app-shell {
  position: relative;
  z-index: var(--z-app);
  display: flex;
  height: 100vh;
  height: 100dvh;
  overflow: hidden;
}

/* ── 侧边栏外壳：负责宽度与收起动画 ──
   用 margin-left 负值而不是 grid-template-columns：
   margin 在所有浏览器都能插值，动画稳定；原来直接改 grid-template-columns 没有声明
   transition，所以收起是"瞬间跳变"，看起来就不丝滑。
   opacity 与 margin-left 用同一时长，否则淡出会先结束、中途看着像"突然没了"；
   visibility 延迟到动画结束再切，既让键盘 Tab 进不去，也不切断动画。 */
.sidebar-wrap {
  flex: 0 0 280px;
  width: 280px;
  min-width: 0;
  transition: margin-left 280ms var(--ease), opacity 280ms var(--ease), visibility 0s linear;
}

.app-shell.sidebar-collapsed .sidebar-wrap {
  margin-left: -280px;
  opacity: 0;
  visibility: hidden;
  pointer-events: none;
  transition: margin-left 280ms var(--ease), opacity 280ms var(--ease), visibility 0s linear 280ms;
}

/* 宽屏隐藏遮罩；窄屏作为覆盖抽屉的半透明背景，点击即可收回侧边栏 */
.sidebar-backdrop {
  display: none;
}

/* ── 工作区 ── */
.workspace {
  position: relative;
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  overflow: hidden;
  background: var(--bg);
}

/* ── 昼夜双生「右隅微光」淡入插画壁纸层 ── */
.corner-glow-backdrop {
  position: absolute;
  inset: 0;
  z-index: 0;
  pointer-events: none;
  overflow: hidden;
  transition: background 320ms var(--ease);
}

.corner-glow-backdrop.is-dark {
  background: linear-gradient(165deg, #090c14 0%, #0b0e17 55%, #0d1220 100%);
}

.corner-glow-backdrop.is-light {
  background: linear-gradient(165deg, #faf9f5 0%, #faf8f3 58%, #f6f1e8 100%);
}

/* 对话态 / 功能页：插画退居右下角「右隅微光」，径向羽化无边界，绝不干扰正文阅读 */
.corner-glow-art {
  position: absolute;
  right: -2%;
  bottom: -2%;
  width: min(62%, 780px);
  height: min(78%, 680px);
  object-fit: cover;
  object-position: 50% 22%;
  -webkit-mask-image: radial-gradient(ellipse 68% 74% at 68% 68%, rgba(0, 0, 0, 0.96) 0%, rgba(0, 0, 0, 0.52) 44%, transparent 76%);
  mask-image: radial-gradient(ellipse 68% 74% at 68% 68%, rgba(0, 0, 0, 0.96) 0%, rgba(0, 0, 0, 0.52) 44%, transparent 76%);
  transition: opacity 420ms var(--ease), transform 420ms var(--ease);
}

.corner-glow-backdrop.is-dark .corner-glow-art {
  opacity: 0.30;
  filter: saturate(0.95) brightness(0.92);
}

/* 浅色暖纸模式用 multiply 让画布白底无缝化进 #FAF9F5，对话态更克制保护炭墨黑字对比度 */
.corner-glow-backdrop.is-light .corner-glow-art {
  width: min(58%, 740px);
  height: min(74%, 640px);
  opacity: 0.24;
  mix-blend-mode: multiply;
  filter: saturate(0.92) contrast(0.96);
}

.corner-glow-veil {
  position: absolute;
  inset: 0;
}

.corner-glow-backdrop.is-dark .corner-glow-veil {
  background:
    radial-gradient(560px 420px at 88% 90%, rgba(125, 162, 248, 0.10), transparent 64%),
    linear-gradient(180deg, rgba(11, 14, 23, 0.34) 0%, rgba(11, 14, 23, 0.08) 45%, rgba(11, 14, 23, 0.42) 100%);
}

.corner-glow-backdrop.is-light .corner-glow-veil {
  background:
    radial-gradient(540px 400px at 88% 90%, rgba(204, 120, 92, 0.06), transparent 64%),
    linear-gradient(180deg, rgba(250, 249, 245, 0.46) 0%, rgba(250, 249, 245, 0.08) 48%, rgba(250, 249, 245, 0.36) 100%);
}

/* 欢迎页态（无消息时）：插画居中淡入全屏铺开，昼夜同构图无缝切换 */
.corner-glow-backdrop.is-welcome .corner-glow-art {
  right: 0;
  bottom: 0;
  inset: 0;
  width: 100%;
  height: 100%;
  object-position: 50% 22%;
  -webkit-mask-image: radial-gradient(ellipse 78% 82% at 52% 44%, rgba(0, 0, 0, 0.95) 28%, rgba(0, 0, 0, 0.45) 68%, transparent 96%);
  mask-image: radial-gradient(ellipse 78% 82% at 52% 44%, rgba(0, 0, 0, 0.95) 28%, rgba(0, 0, 0, 0.45) 68%, transparent 96%);
}

.corner-glow-backdrop.is-dark.is-welcome .corner-glow-art {
  opacity: 0.44;
  filter: saturate(0.96) brightness(0.90);
}

.corner-glow-backdrop.is-light.is-welcome .corner-glow-art {
  opacity: 0.42;
  mix-blend-mode: multiply;
  filter: saturate(0.94) contrast(0.96);
}

.corner-glow-backdrop.is-dark.is-welcome .corner-glow-veil {
  background:
    radial-gradient(640px 460px at 50% 44%, transparent 22%, rgba(11, 14, 23, 0.56) 100%),
    linear-gradient(180deg, rgba(11, 14, 23, 0.46) 0%, rgba(11, 14, 23, 0.14) 42%, rgba(11, 14, 23, 0.72) 100%);
}

.corner-glow-backdrop.is-light.is-welcome .corner-glow-veil {
  background:
    radial-gradient(640px 460px at 50% 44%, transparent 26%, rgba(250, 249, 245, 0.58) 100%),
    linear-gradient(180deg, rgba(250, 249, 245, 0.44) 0%, rgba(250, 249, 245, 0.08) 44%, rgba(250, 249, 245, 0.74) 100%);
}

.topbar {
  flex: none;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 11px 18px;
  border-bottom: 1px solid var(--border);
  /* 开背景时顶栏有 backdrop-filter，会形成层叠上下文；不显式给层级的话，
     DOM 顺序更靠后的主内容区会整体画在顶栏之上，右上角的模式下拉/
     通知下拉展开后就被内容盖住、点不到（实测踩过）。层级要压过 sticky(5)、
     低于弹层 overlay(80)，让抽屉/对话框依旧盖过顶栏。 */
  position: relative;
  z-index: var(--z-topbar);
}

.topbar.glass {
  border-bottom-color: var(--glass-border);
}

.topbar-left {
  display: flex;
  align-items: center;
  gap: 10px;
  min-width: 0;
}

.topbar-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex: none;
}

.icon-btn {
  width: 30px;
  height: 30px;
  border-radius: var(--radius-pill);
  color: var(--text-dim);
  display: inline-grid;
  place-items: center;
  flex: none;
  transition: all var(--fast);
}

.icon-btn:hover {
  background: var(--hover);
  color: var(--text);
}

.page-title {
  font-size: 15px;
  font-weight: 650;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.back-btn {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  flex: none;
  min-width: 32px;
  min-height: 32px;
  padding: 0 6px;
  border-radius: var(--radius-pill);
  color: var(--text-muted);
  font-size: 13px;
}

.back-btn:hover {
  background: var(--hover);
  color: var(--text);
}

/* ── 作用域下拉（仅知识库模式） ── */
.scope-group {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
}

.scope-select {
  height: 30px;
  padding: 0 10px;
  border-radius: var(--radius-pill);
  border: 1px solid var(--border);
  background: var(--bg-2);
  color: var(--text-muted);
  font-size: 12px;
  max-width: 220px;
  transition: color var(--fast), border-color var(--fast), background var(--fast);
}

.scope-select:hover:not(:disabled) {
  color: var(--accent);
  border-color: color-mix(in srgb, var(--accent) 30%, var(--border));
}

.scope-clear-btn {
  height: 26px;
  padding: 0 9px;
  border-radius: var(--radius-pill);
  border: 1px solid color-mix(in srgb, var(--accent) 35%, var(--border));
  background: var(--accent-soft);
  color: var(--accent);
  font-size: 11px;
  font-weight: 600;
  white-space: nowrap;
  cursor: pointer;
  transition: all var(--fast);
}

.scope-clear-btn:hover {
  background: color-mix(in srgb, var(--accent) 18%, var(--bg-2));
}

.chip {
  height: 30px;
  padding: 0 12px;
  border-radius: var(--radius-pill);
  border: 1px solid var(--border);
  background: var(--bg-2);
  color: var(--text-muted);
  font-size: 12px;
  white-space: nowrap;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  transition: color var(--fast), border-color var(--fast), background var(--fast);
}

.chip:hover {
  color: var(--accent);
  background: var(--bg-3);
  border-color: color-mix(in srgb, var(--accent) 30%, var(--border));
}

.workspace-body {
  position: relative;
  z-index: 1;
  flex: 1;
  min-height: 0;
  overflow: hidden;
  display: flex;
  flex-direction: column;
}

/* ── 窄屏：侧边栏变成覆盖式抽屉 + 右侧半透明遮罩 ── */
@media (max-width: 860px) {
  .sidebar-wrap {
    position: fixed;
    inset: 0 auto 0 0;
    width: min(300px, 86vw);
    z-index: var(--z-overlay);
    box-shadow: var(--shadow-lv3);
    background: var(--sidebar-bg);
    /* 抽屉自己滚：滚到尽头时不要把滚动传给背后的页面 */
    overscroll-behavior: contain;
    /* 刘海：抽屉是通顶的，顶部要让开状态栏；
       底部安全区由 AppSidebar 自己的账号区处理，这里不再重复加，否则会双倍留白 */
    padding-top: var(--safe-top);
    transition: transform var(--base), visibility 0s linear;
  }

  .app-shell.sidebar-collapsed .sidebar-wrap {
    margin-left: 0;
    opacity: 1;
    transform: translateX(-100%);
    visibility: hidden;
    pointer-events: none;
    transition: transform var(--base), visibility 0s linear var(--base);
  }

  .sidebar-backdrop {
    display: block;
    position: fixed;
    inset: 0;
    z-index: calc(var(--z-overlay) - 1);
    background: rgba(0, 0, 0, 0.38);
    -webkit-backdrop-filter: blur(2px);
    backdrop-filter: blur(2px);
    opacity: 1;
    visibility: visible;
    transition: opacity var(--base), visibility 0s linear;
  }

  .app-shell.sidebar-collapsed .sidebar-backdrop {
    opacity: 0;
    visibility: hidden;
    pointer-events: none;
    transition: opacity var(--base), visibility 0s linear var(--base);
  }
}

/* ── 手机端顶栏紧凑化：防止多胶囊挤压溢出 ── */
@media (max-width: 640px) {
  .topbar {
    /* 顶栏通顶，必须让出状态栏高度；左右也要躲开横屏时的刘海 */
    padding: calc(8px + var(--safe-top)) calc(10px + var(--safe-right)) 8px
      calc(10px + var(--safe-left));
    gap: 6px;
  }

  .topbar-left {
    gap: 6px;
    /* 兜底：极端窄屏（≤320px）时优先保住右侧操作区，让作用域下拉被裁切 */
    overflow: hidden;
  }

  .topbar-actions {
    gap: 6px;
  }

  /* 触控目标放大到 32px（桌面 30px 是鼠标尺寸，手指点着偏小） */
  .icon-btn,
  .chip {
    width: 32px;
    height: 32px;
  }

  .chip {
    padding: 0;
  }

  .chip-label {
    display: none;
  }

  .back-label {
    display: none;
  }

  .scope-select {
    height: 32px;
    max-width: 126px;
    padding: 0 6px;
  }
}
</style>
