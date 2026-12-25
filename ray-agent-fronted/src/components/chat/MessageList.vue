<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'

import MessageBubble from '@/components/chat/MessageBubble.vue'
import RayIcon from '@/components/ui/RayIcon.vue'
import { useAuthStore } from '@/stores/auth'
import { useUiStore } from '@/stores/ui'
import { useAssistantStore } from '@/stores/assistant'

/**
 * 消息列表（滚动容器）
 *
 * 自动滚动的取舍：只有「用户本来就在底部」时才随流式内容下滚。
 * 用户主动上滚阅读历史时绝不再把他拉回底部，但流式期间仍给一个「回到底部」的浮动按钮。
 */
const props = defineProps({
  messages: { type: Array, default: () => [] },
  conversationKey: { type: String, default: '' },
  loading: { type: Boolean, default: false },
  transferring: { type: Boolean, default: false },
  writing: { type: Boolean, default: false },
  mode: { type: String, default: 'agent' },
  /** 全局流式进行中：转发给错误气泡的重试按钮 */
  retrying: { type: Boolean, default: false },
})

const emit = defineEmits(['open-citation', 'retry-full', 'transfer-agent', 'write-kb', 'quick-send', 'retry'])

const auth = useAuthStore()
const ui = useUiStore()
const assistant = useAssistantStore()

watch(() => [auth.user?.userId, props.loading, props.messages.length], ([userId, loading, count]) => {
  if (!loading && !count) ui.offerWelcomeCards(userId)
}, { immediate: true })

const userName = computed(() => auth.displayName || '朋友')

const greetingTime = computed(() => {
  const hour = new Date().getHours()
  if (hour < 6) return '夜深了'
  if (hour < 12) return '早上好'
  if (hour < 18) return '下午好'
  return '晚上好'
})

const promptCards = [
  {
    title: '智能笔记问答',
    desc: '深度提炼与剖析长篇笔记，提取核心观点与结构化脉络',
    prompt: '帮我系统介绍你的知识库与智能问答功能，以及如何高效使用你',
    icon: 'sparkles',
    iconColor: 'var(--accent)',
    bgColor: 'var(--accent-soft)',
  },
  {
    title: '模拟面试演练',
    desc: '结合知识库材料，对我进行全真技术问答深度演练',
    prompt: '我想基于知识库进行一场针对核心技术体系的模拟面试',
    icon: 'graduation',
    iconColor: 'var(--text)',
    bgColor: 'var(--bg-2)',
  },
  {
    title: '知识库精准检索',
    desc: '跨文档混合检索与邻近精读，定位切片并溯源引用原文',
    prompt: '在知识库中检索关键核心概念，并给出详细的知识点分析',
    icon: 'search',
    iconColor: 'var(--accent)',
    bgColor: 'var(--accent-soft)',
  },
  {
    title: '架构设计与加固',
    desc: '探讨后端分层设计、出站安全防线与高并发服务调度',
    prompt: '结合当前项目架构，探讨如何做好分布式系统设计与安全防护',
    icon: 'shield',
    iconColor: 'var(--text)',
    bgColor: 'var(--bg-2)',
  },
]

const scroller = ref(null)
const stream = ref(null)
const atBottom = ref(true)
let rafId = 0
let resizeObserver = null
let positioning = false

/** 距底部 48px 以内都算「在底部」，避免像素级抖动导致判定反复横跳 */
function checkBottom() {
  const el = scroller.value
  if (!el) return
  atBottom.value = el.scrollHeight - el.scrollTop - el.clientHeight < 48
}

function onScroll() {
  if (!positioning) checkBottom()
}

function onUserScroll() {
  cancelAnimationFrame(rafId)
  positioning = false
  checkBottom()
}

/** 用 rAF 合并连续滚动请求：流式每几十毫秒来一次 delta，直接同步滚动会打断用户手势 */
function scrollToBottom(force = false, smooth = false) {
  if (force) atBottom.value = true
  if (!force && !atBottom.value) return
  cancelAnimationFrame(rafId)
  positioning = true
  rafId = requestAnimationFrame(() => {
    const el = scroller.value
    positioning = false
    if (!el) return
    if (smooth) {
      el.scrollTo({ top: el.scrollHeight, behavior: 'smooth' })
    } else {
      el.scrollTop = el.scrollHeight
    }
    atBottom.value = true
  })
}

// 消息数量 / 最后一条的长度变化都触发（流式增量只改最后一条的 content）
watch(
  () => [props.messages.length, props.messages[props.messages.length - 1]?.content],
  () => scrollToBottom(),
  { flush: 'post' },
)

// 切换会话（首条消息 ID 变化）或首次载入历史时直接定位到底部（无平滑滚动动画，避免整屏长距离滚屏卡顿）
watch(
  () => [props.conversationKey, props.messages[0]?.renderKey || props.messages[0]?.id, props.messages.length, props.loading],
  async ([key, firstId, len, loading], [prevKey, prevFirstId, prevLen, wasLoading] = []) => {
    const switched = key !== prevKey || firstId !== prevFirstId
    if (switched) atBottom.value = true
    // 空会话是欢迎页：手机上一屏放不下「问候 + 卡片」，滚到底会把开场问候顶出视口
    if (!len || loading) return
    if (switched || wasLoading || len < (prevLen ?? 0) || prevLen === undefined) {
      await nextTick()
      scrollToBottom(true, false)
    }
  },
  { flush: 'post' },
)

onMounted(() => {
  // Markdown、代码块和图片可能晚于消息变化完成布局，按实际高度继续定位。
  if (typeof ResizeObserver !== 'undefined') {
    resizeObserver = new ResizeObserver(() => scrollToBottom())
    if (stream.value) resizeObserver.observe(stream.value)
    if (scroller.value) resizeObserver.observe(scroller.value)
  }
  if (props.messages.length) scrollToBottom(true, false)
})
onBeforeUnmount(() => {
  cancelAnimationFrame(rafId)
  resizeObserver?.disconnect()
})

defineExpose({ scrollToBottom, atBottom })
</script>

<template>
  <div class="list-wrap">
    <div ref="scroller" class="scroller" @scroll.passive="onScroll" @wheel.passive="onUserScroll" @touchmove.passive="onUserScroll" @pointerdown="onUserScroll" @keydown="onUserScroll">
      <!-- 历史消息加载态：骨架条比转圈更接近最终布局 -->
      <div v-if="loading" class="history-loading" role="status" aria-label="正在加载历史消息">
        <span v-for="i in 3" :key="i" class="skeleton" :style="{ width: `${60 + i * 8}%` }"></span>
      </div>

      <!-- 欢迎态：浅色暖纸水彩 / 深色星夜插画，居中磨砂问候卡无缝切昼夜 -->
      <section v-else-if="!messages.length" class="welcome" :class="{ 'is-dark': ui.isDark, 'is-light': !ui.isDark }">
        <div class="hero-top">
          <div class="hero-badge">
            <img class="hero-avatar" :src="assistant.avatarSrc" alt="" aria-hidden="true" @error="assistant.useDefaultAvatar()" />
            <span>{{ assistant.name }} 工作台助手</span>
          </div>
          <h2 class="hero-title">
            <span class="welcome-greeting">{{ greetingTime }}，{{ userName }}</span>
          </h2>
          <p class="hero-sub">{{ ui.showWelcomeCards ? '今天有什么可以协助你的？点击下方卡片或在底部直接提问' : '今天有什么可以协助你的？在底部输入问题，开始新的对话' }}</p>
        </div>

        <div v-if="ui.showWelcomeCards" class="cards-grid">
          <button
            v-for="card in promptCards"
            :key="card.title"
            type="button"
            class="prompt-card"
            @click="emit('quick-send', card.prompt)"
          >
            <div class="card-top">
              <span class="card-icon" :style="{ background: card.bgColor, color: card.iconColor }">
                <RayIcon :name="card.icon" :size="16" />
              </span>
              <span class="card-arrow"><RayIcon name="arrow-right" :size="13" /></span>
            </div>
            <strong class="card-title">{{ card.title }}</strong>
            <p class="card-desc">{{ card.desc }}</p>
          </button>
        </div>
      </section>

      <!-- 流式区域用 aria-live：屏幕阅读器会跟着播报新增内容 -->
      <div ref="stream" class="stream" role="log" aria-live="polite" aria-relevant="additions text" aria-label="对话消息">
        <MessageBubble
          v-for="message in messages"
          :key="message.renderKey || message.id"
          :message="message"
          :mode="mode"
          :transferring="transferring"
          :writing="writing"
          @open-citation="emit('open-citation', $event)"
          :retrying="retrying"
          @retry="emit('retry', $event)"
          @retry-full="emit('retry-full')"
          @transfer-agent="emit('transfer-agent')"
          @write-kb="emit('write-kb', $event)"
        />
      </div>
    </div>

    <button
      v-if="!atBottom"
      type="button"
      class="to-bottom"
      aria-label="回到最新消息"
      @click="scrollToBottom(true, true)"
    >
      <RayIcon name="arrow-down" :size="14" /> 回到底部
    </button>
  </div>
</template>

<style scoped>
.list-wrap {
  position: relative;
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
}

.scroller {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 18px 24px 12px;
}

.stream {
  display: grid;
  gap: 20px;
  max-width: 840px;
  margin: 0 auto;
  width: 100%;
  min-width: 0;
  grid-template-columns: minmax(0, 1fr);
}

/* 性能保障：针对长对话启用现代浏览器的内容可见性虚拟化 */
.stream > * {
  content-visibility: auto;
  contain-intrinsic-size: 0 80px;
}

/* ── Gemini 欢迎态 ── */
.welcome {
  max-width: 820px;
  margin: 4vh auto 0;
  padding: 0 10px;
  animation: ray-fade-up var(--slow) both;
}

.hero-top {
  text-align: left;
  margin-bottom: 28px;
}

.hero-badge {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 4px 12px 4px 6px;
  border-radius: var(--radius-pill);
  background: var(--bg-2);
  border: 1px solid var(--border);
  font-size: 12px;
  font-weight: 500;
  color: var(--text-muted);
  margin-bottom: 14px;
}

.hero-avatar {
  display: block;
  width: 22px;
  height: 22px;
  border-radius: 50%;
  object-fit: cover;
  flex: none;
}

.hero-title {
  font-family: var(--font);
  font-size: 30px;
  font-weight: 600;
  line-height: 1.3;
  letter-spacing: -0.025em;
  color: var(--text);
}

.welcome-greeting {
  color: var(--text);
}

/* 欢迎态双主题居中磨砂浮卡：切换昼夜零位移跳变 */
.welcome.is-dark,
.welcome.is-light {
  display: flex;
  flex-direction: column;
  align-items: center;
  margin-top: 20vh;
}

.welcome.is-dark .hero-top,
.welcome.is-light .hero-top {
  text-align: center;
  display: flex;
  flex-direction: column;
  align-items: center;
  padding: 20px 30px;
  border-radius: 16px;
  -webkit-backdrop-filter: blur(16px) saturate(1.2);
  backdrop-filter: blur(16px) saturate(1.2);
}

.welcome.is-dark .hero-top {
  background: rgba(14, 18, 30, 0.74);
  border: 1px solid rgba(148, 163, 184, 0.18);
  box-shadow: 0 12px 38px rgba(3, 6, 15, 0.48);
}

.welcome.is-light .hero-top {
  background: rgba(250, 249, 245, 0.78);
  border: 1px solid rgba(20, 20, 19, 0.09);
  box-shadow: 0 8px 28px rgba(20, 20, 19, 0.06);
}

.welcome.is-dark .hero-title,
.welcome.is-light .hero-title {
  font-size: 24px;
  font-weight: 600;
  letter-spacing: -0.015em;
}

.welcome.is-dark .hero-badge {
  background: rgba(24, 31, 50, 0.78);
  border-color: rgba(148, 163, 184, 0.18);
}

.welcome.is-light .hero-badge {
  background: rgba(242, 238, 230, 0.86);
  border-color: rgba(20, 20, 19, 0.08);
}

.welcome.is-dark .prompt-card,
.welcome.is-light .prompt-card {
  -webkit-backdrop-filter: blur(12px);
  backdrop-filter: blur(12px);
}

.hero-sub {
  margin-top: 8px;
  font-size: 15px;
  color: var(--text-muted);
  line-height: 1.5;
}

/* ── 灵感卡片网格 ── */
.cards-grid {
  display: grid;
  grid-template-columns: repeat(2, 1fr);
  gap: 12px;
}

.prompt-card {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  text-align: left;
  padding: 16px 18px;
  border-radius: var(--radius-lg);
  border: 1px solid var(--border);
  background: var(--panel-bg);
  box-shadow: var(--shadow-lv1);
  transition: transform var(--fast), border-color var(--fast), box-shadow var(--fast);
}

.prompt-card:hover {
  transform: translateY(-2px);
  border-color: color-mix(in srgb, var(--accent) 35%, var(--border));
  box-shadow: var(--shadow-lv2);
}

.card-top {
  width: 100%;
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 12px;
}

.card-icon {
  width: 32px;
  height: 32px;
  border-radius: 10px;
  display: grid;
  place-items: center;
}

.card-arrow {
  color: var(--text-dim);
  opacity: 0;
  transform: translateX(-4px);
  transition: opacity var(--fast), transform var(--fast), color var(--fast);
}

.prompt-card:hover .card-arrow {
  opacity: 1;
  transform: translateX(0);
  color: var(--accent);
}

.card-title {
  font-size: 14.5px;
  font-weight: 600;
  color: var(--text);
  margin-bottom: 4px;
}

.card-desc {
  font-size: 12.5px;
  line-height: 1.5;
  color: var(--text-muted);
}

/* ── 历史加载骨架 ── */
.history-loading {
  display: grid;
  gap: 14px;
  max-width: 820px;
  margin: 0 auto;
  padding: 16px 0;
}

.skeleton {
  height: 20px;
  border-radius: var(--radius-pill);
  background: linear-gradient(90deg, var(--hover) 0%, var(--active) 50%, var(--hover) 100%);
  background-size: 200% 100%;
  animation: ray-shimmer 1.4s infinite linear;
}

.skeleton:nth-child(even) {
  margin-left: auto;
}

/* ── 回到底部 ── */
.to-bottom {
  position: absolute;
  right: 28px;
  bottom: 20px;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 34px;
  padding: 0 14px;
  border-radius: var(--radius-pill);
  border: 1px solid var(--border-2);
  background: var(--panel-bg);
  color: var(--text-muted);
  font-size: 12.5px;
  font-weight: 500;
  box-shadow: var(--shadow-lv2);
  animation: ray-fade-in var(--fast) both;
  transition: color var(--fast), transform var(--fast);
}

.to-bottom:hover {
  color: var(--accent);
  transform: translateY(-1px);
}

@media (max-width: 640px) {
  .scroller {
    padding: 12px calc(14px + var(--safe-right)) 8px calc(14px + var(--safe-left));
  }
  /* 手机上竖向空间紧张：问候区与卡片一起收一档，让 4 张灵感卡尽量一屏露全 */
  .hero-top {
    margin-bottom: 18px;
  }
  .hero-badge {
    margin-bottom: 10px;
    padding: 3px 10px 3px 5px;
    font-size: 11.5px;
  }
  .hero-avatar {
    width: 20px;
    height: 20px;
  }
  .hero-title {
    font-size: 26px;
  }
  .hero-sub {
    margin-top: 6px;
    font-size: 13.5px;
  }
  .cards-grid {
    grid-template-columns: 1fr;
    gap: 10px;
  }
  .prompt-card {
    padding: 13px 15px;
    border-radius: var(--radius-md);
  }
  .card-desc {
    font-size: 12.5px;
    line-height: 1.55;
  }
}
</style>
