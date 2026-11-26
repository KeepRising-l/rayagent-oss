<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'

import { MODES, modeByRouteName } from '@/constants/modes'
import RayIcon from '@/components/ui/RayIcon.vue'
import { useUiStore } from '@/stores/ui'
import { useChatStore } from '@/stores/chat'

/**
 * 右上角的「模式按钮」：收起时只显示当前模式，点开才列出三个模式
 *
 * 为什么不是常驻的分段控件：用户明确要求界面更干净——一排两个大胶囊太占地方，
 * 而且模式切换是低频操作，收进一个按钮即可。
 *
 * 自动识别与智能问答共用对话和侧栏，仅切换请求方式；
 * 知识库问答切换到 /kb。回答方式持久保存，刷新后继续使用。
 */
const ui = useUiStore()
const chat = useChatStore()
const route = useRoute()
const router = useRouter()

const open = ref(false)
const wrapRef = ref(null)

const current = computed(() => {
  if (route.name === 'chat' && chat.agentRouting === 'auto') return MODES[0]
  return modeByRouteName(route.name) || MODES[0]
})

/** 切到某模式：优先回到该模式上次停留的位置（含 sessionId），没有就回它的根路径 */
function goTo(mode) {
  open.value = false
  if (mode.id === current.value.id && route.name === mode.routeName) return
  if (mode.routeName === 'chat') {
    chat.setAgentRouting(mode.chatMode)
    // 同一会话内切换回答方式，保留消息、草稿与进行中的回答。
    if (route.name === 'chat') return
  }
  const fallback = { name: mode.routeName }
  const remembered = ui.routeForMode(mode.routeName === 'chat' ? 'agent' : mode.id, '')
  if (remembered) {
    router.push(remembered)
  } else {
    router.push(fallback)
  }
}

function onDocumentClick(event) {
  if (!open.value) return
  if (wrapRef.value && !wrapRef.value.contains(event.target)) open.value = false
}

function onKeydown(event) {
  if (event.key === 'Escape') open.value = false
}

onMounted(() => {
  document.addEventListener('click', onDocumentClick)
  document.addEventListener('keydown', onKeydown)
})

onBeforeUnmount(() => {
  document.removeEventListener('click', onDocumentClick)
  document.removeEventListener('keydown', onKeydown)
})

// 路由一变（含用户直接改地址）就收起菜单，避免菜单停在"上一个模式"
watch(() => route.fullPath, () => {
  open.value = false
})
</script>

<template>
  <div ref="wrapRef" class="mode-switch">
    <button
      class="mode-btn"
      type="button"
      :aria-expanded="open ? 'true' : 'false'"
      aria-haspopup="menu"
      :aria-label="`当前模式：${current.label}，点击切换`"
      @click="open = !open"
    >
      <RayIcon :name="current.icon" :size="14" />
      <span class="mode-label">{{ current.label }}</span>
      <span class="caret" :class="{ up: open }" aria-hidden="true">
        <RayIcon name="chevron-down" :size="12" />
      </span>
    </button>

    <Transition name="pop">
      <div v-if="open" class="menu" role="menu" aria-label="选择模式">
        <p class="menu-title">选择模式</p>
        <button
          v-for="mode in MODES"
          :key="mode.id"
          class="menu-item"
          type="button"
          role="menuitemradio"
          :aria-checked="mode.id === current.id ? 'true' : 'false'"
          :class="{ active: mode.id === current.id }"
          @click="goTo(mode)"
        >
          <RayIcon class="item-icon" :name="mode.icon" :size="16" />
          <span class="item-text">
            <span class="item-label">{{ mode.label }}</span>
            <span class="item-hint">{{ mode.hint }}</span>
          </span>
          <RayIcon v-if="mode.id === current.id" class="tick" name="check" :size="13" />
        </button>
      </div>
    </Transition>
  </div>
</template>

<style scoped>
.mode-switch {
  position: relative;
  flex: none;
}

.mode-btn {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 30px;
  padding: 0 11px;
  border-radius: var(--radius-pill);
  /* 必须用不透明底：主区背景是视频，纯 accent-soft 半透明压在亮部会看不清文字，
     而这是最重要的控件。用"accent 混入 input-bg"既有强调色又保证对比度。 */
  background: color-mix(in srgb, var(--accent) 12%, var(--input-bg));
  border: 1px solid color-mix(in srgb, var(--accent) 45%, transparent);
  color: var(--accent);
  font-size: 12px;
  font-weight: 650;
  transition: background var(--fast), border-color var(--fast), color var(--fast);
}

.mode-btn:hover {
  background: color-mix(in srgb, var(--accent) 22%, var(--input-bg));
}

.mode-icon {
  font-size: 13px;
}

/* caret 用 span 包一层：RayIcon 自身有 translateY 校正，
   旋转写在包裹层上可以避免两条 transform 互相覆盖 */
.caret {
  display: inline-grid;
  place-items: center;
  transition: transform var(--fast);
}

.caret.up {
  transform: rotate(180deg);
}

/* ── 下拉 ── */
.menu {
  position: absolute;
  top: calc(100% + 8px);
  right: 0;
  z-index: var(--z-dropdown);
  min-width: 216px;
  padding: 6px;
  border-radius: var(--radius-lg);
  background: var(--glass-bg-strong);
  border: 1px solid var(--glass-border);
  box-shadow: var(--shadow-lv3);
  -webkit-backdrop-filter: blur(var(--glass-blur)) saturate(var(--glass-saturate));
  backdrop-filter: blur(var(--glass-blur)) saturate(var(--glass-saturate));
}

.menu-title {
  font-size: 11px;
  color: var(--text-dim);
  padding: 4px 8px 6px;
}

.menu-item {
  width: 100%;
  display: flex;
  align-items: center;
  gap: 9px;
  padding: 8px 9px;
  border-radius: var(--radius-md);
  text-align: left;
  color: var(--text-muted);
  transition: background var(--fast), color var(--fast);
}

.menu-item:hover {
  background: var(--hover);
  color: var(--text);
}

.menu-item.active {
  background: var(--accent-soft);
  color: var(--accent);
}

.item-icon {
  flex: none;
}

.item-text {
  display: grid;
  min-width: 0;
  flex: 1;
}

.item-label {
  font-size: 13px;
  font-weight: 600;
}

.item-hint {
  font-size: 11px;
  color: var(--text-dim);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.menu-item.active .item-hint {
  color: color-mix(in srgb, var(--accent) 70%, var(--text-dim));
}

.tick {
  flex: none;
}

.pop-enter-active,
.pop-leave-active {
  transition: opacity var(--fast), transform var(--fast);
}

.pop-enter-from,
.pop-leave-to {
  opacity: 0;
  transform: translateY(-6px) scale(0.98);
}

/* ── 移动端：顶栏寸土寸金，模式按钮压缩成图标胶囊 ── */
@media (max-width: 640px) {
  .mode-btn {
    height: 32px;
    padding: 0 10px;
    gap: 5px;
  }

  .mode-label {
    max-width: 68px;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }

  .menu {
    min-width: 0;
    width: min(232px, calc(100vw - 20px));
  }

  .menu-item {
    padding: 10px 9px;
  }
}

/* 竖屏小屏（≤480px）：名称与箭头都让位，只留模式图标；
   完整名称在展开后的菜单里，aria-label 仍会读给读屏用户 */
@media (max-width: 480px) {
  .mode-btn {
    width: 32px;
    padding: 0;
    justify-content: center;
    gap: 0;
  }

  .mode-label,
  .caret {
    display: none;
  }
}
</style>
