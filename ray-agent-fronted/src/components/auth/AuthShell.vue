<script setup>
import AuthSpaceScene from '@/components/auth/AuthSpaceScene.vue'
import RayBrandMark from '@/components/ui/RayBrandMark.vue'
import RayIcon from '@/components/ui/RayIcon.vue'
import { useUiStore } from '@/stores/ui'

defineProps({
  title: { type: String, required: true },
  subtitle: { type: String, default: '' }
})

const ui = useUiStore()
</script>

<template>
  <div class="auth-shell">
    <AuthSpaceScene />

    <header class="auth-topbar">
      <router-link to="/" class="brand-link" aria-label="RayAgent 首页">
        <RayBrandMark compact size="sm" />
      </router-link>

      <div class="topbar-actions">
        <router-link to="/" class="back-link">返回首页</router-link>
        <button
          type="button"
          class="theme-btn"
          :aria-label="ui.isDark ? '切换亮色模式' : '切换暗色模式'"
          :title="ui.isDark ? '切换亮色模式' : '切换暗色模式'"
          @click="ui.toggleTheme()"
        >
          <RayIcon :name="ui.isDark ? 'sun' : 'moon'" :size="15" />
        </button>
      </div>
    </header>

    <main class="auth-body">
      <section class="auth-card" aria-label="账号认证表单">
        <header class="card-head">
          <h2 class="card-title">{{ title }}</h2>
          <p v-if="subtitle" class="card-sub">{{ subtitle }}</p>
        </header>
        <slot />
      </section>
    </main>

    <footer class="auth-footer">
      <span>© 2026 RayAgent · Personal RAG &amp; Agent Workbench</span>
    </footer>
  </div>
</template>

<style scoped>
.auth-shell {
  position: relative;
  min-height: 100vh;
  display: flex;
  flex-direction: column;
  background: var(--bg);
  color: var(--ink);
  overflow: hidden;
}

.auth-topbar {
  position: relative;
  z-index: 2;
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 20px clamp(20px, 4vw, 44px);
}

.brand-link {
  display: inline-flex;
  align-items: center;
  text-decoration: none;
  color: inherit;
}

.topbar-actions {
  display: inline-flex;
  align-items: center;
  gap: 12px;
}

.back-link {
  font-size: 13px;
  font-weight: 500;
  color: var(--ink-2);
  text-decoration: none;
  padding: 6px 10px;
  border-radius: 8px;
  transition: color var(--fast) var(--ease), background var(--fast) var(--ease);
}

.back-link:hover {
  color: var(--ink);
  background: var(--panel-bg-2);
}

.theme-btn {
  width: 34px;
  height: 34px;
  border-radius: 10px;
  border: 1px solid var(--border);
  background: color-mix(in srgb, var(--panel-bg) 82%, transparent);
  backdrop-filter: blur(10px);
  color: var(--ink-2);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
  transition: color var(--fast) var(--ease), border-color var(--fast) var(--ease), background var(--fast) var(--ease);
}

.theme-btn:hover {
  color: var(--ink);
  border-color: var(--border-2);
  background: var(--panel-bg);
}

.auth-body {
  position: relative;
  z-index: 2;
  flex: 1;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 24px 16px;
}

.auth-card {
  width: min(396px, 100%);
  padding: 38px 36px 32px;
  border-radius: 16px;
  background: color-mix(in srgb, var(--panel-bg) 74%, transparent);
  -webkit-backdrop-filter: blur(24px) saturate(110%);
  backdrop-filter: blur(24px) saturate(110%);
  border: 1px solid color-mix(in srgb, var(--border-2) 80%, transparent);
  box-shadow:
    inset 0 1px 0 color-mix(in srgb, #ffffff 38%, transparent),
    0 24px 60px -20px rgba(20, 18, 16, 0.14),
    0 4px 16px -4px rgba(20, 18, 16, 0.06);
}

@media (min-width: 960px) {
  .auth-body {
    justify-content: flex-end;
    padding: 24px clamp(40px, 9vw, 148px) 24px 32px;
  }
}

.card-head {
  margin-bottom: 24px;
}

.card-title {
  margin: 0;
  font-family: var(--font-serif);
  font-size: 27px;
  line-height: 1.25;
  font-weight: 500;
  letter-spacing: -0.025em;
  color: var(--ink);
}

.card-sub {
  margin: 6px 0 0;
  font-size: 13.5px;
  line-height: 1.5;
  color: var(--ink-2);
}

.auth-card :deep(.ray-field .ray-field-box) {
  background: color-mix(in srgb, var(--panel-bg-2) 82%, transparent);
  border-color: var(--border);
  border-radius: 10px;
}

.auth-card :deep(.ray-field .ray-field-box:focus-within) {
  background: var(--panel-bg);
  border-color: var(--accent);
  box-shadow: 0 0 0 3px color-mix(in srgb, var(--accent) 16%, transparent);
}

.auth-card :deep(.ray-field .ray-field-box input:focus-visible) {
  outline: none;
}

.auth-card :deep(.ray-field.has-error .ray-field-box) {
  border-color: var(--danger);
}

.auth-card :deep(.ray-field.has-error .ray-field-box:focus-within) {
  box-shadow: 0 0 0 3px color-mix(in srgb, var(--danger) 16%, transparent);
}

.auth-card :deep(.ray-btn.primary) {
  background: var(--ink);
  color: var(--bg);
  border-color: var(--ink);
  box-shadow: none;
}

.auth-card :deep(.ray-btn.primary:hover:not(:disabled)) {
  background: color-mix(in srgb, var(--ink) 88%, var(--accent));
  border-color: color-mix(in srgb, var(--ink) 88%, var(--accent));
}

.auth-footer {
  position: relative;
  z-index: 2;
  text-align: center;
  padding: 14px 20px 20px;
  font-size: 12px;
  color: var(--ink-3);
}

@media (max-width: 520px) {
  .auth-card {
    padding: 28px 22px 24px;
    border-radius: 14px;
  }
}
</style>
