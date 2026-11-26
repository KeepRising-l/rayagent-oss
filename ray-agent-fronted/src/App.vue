<script setup>
import { computed, onMounted } from 'vue'
import { useRoute } from 'vue-router'

import RayToastHost from '@/components/ui/RayToastHost.vue'
import { useUiStore } from '@/stores/ui'

const ui = useUiStore()
const route = useRoute()

// 用动态绑定而不是字面量 src：避免 Vite 把 4MB 视频当成模块打进产物
// 生产环境该文件由 Spring Boot 从 static/bg/ 提供
const bgVideoUrl = '/bg/bg-video.mp4'

// 展示页与登录/注册/重置页始终静态，避免首屏加载 4MB 视频
const AUTH_PATHS = ['/', '/login', '/register', '/forgot']
const showVideoBg = computed(() => ui.background && !AUTH_PATHS.includes(route.path))

onMounted(() => {
  ui.applyTheme()
})
</script>

<template>
  <!-- 全局动态背景：视频缺失时自动降级为渐变光晕 -->
  <!-- v-if：默认关闭时连 4MB 视频都不加载 -->
  <div v-if="showVideoBg" class="bg-layer" aria-hidden="true">
    <div class="bg-fallback"></div>
    <video class="bg-video" autoplay muted loop playsinline preload="auto">
      <source :src="bgVideoUrl" type="video/mp4" />
    </video>
    <div class="bg-veil"></div>
  </div>

  <RouterView v-slot="{ Component, route }">
    <Transition name="route" mode="out-in">
      <!-- key 用顶层匹配路径而不是 route.path：否则 /chat → /chat/37、/chat → /kb
           这类子路由切换会把整个壳层（含侧边栏）销毁重建，
           侧边栏收起动画、会话列表滚动位置都会被打断——这是之前"不丝滑"的一部分原因 -->
      <component :is="Component" :key="route.matched[0]?.name || route.matched[0]?.path || route.path" />
    </Transition>
  </RouterView>

  <RayToastHost />
</template>

<style scoped>
.bg-layer {
  position: fixed;
  inset: 0;
  z-index: var(--z-video);
  overflow: hidden;
  pointer-events: none;
}

.bg-fallback {
  position: absolute;
  inset: 0;
  background:
    radial-gradient(1000px 620px at 12% 8%, var(--glow-1), transparent 62%),
    radial-gradient(880px 560px at 88% 18%, var(--glow-2), transparent 58%),
    radial-gradient(760px 520px at 62% 92%, var(--glow-3), transparent 60%),
    var(--bg);
}

.bg-video {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
  object-fit: cover;
  filter: saturate(1.04);
  transform: scale(1.005);
}

/* 视频之上压一层薄纱，保证前景文字对比度 */
.bg-veil {
  position: absolute;
  inset: 0;
  background: linear-gradient(180deg, transparent 0%, color-mix(in srgb, var(--bg) 26%, transparent) 100%);
}

.route-enter-active,
.route-leave-active {
  transition: opacity var(--base), transform var(--base);
}

.route-enter-from {
  opacity: 0;
  transform: translateY(8px);
}

.route-leave-to {
  opacity: 0;
  transform: translateY(-6px);
}
</style>
