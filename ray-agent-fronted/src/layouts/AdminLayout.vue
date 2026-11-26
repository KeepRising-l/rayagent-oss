<script setup>
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'

import RayBrandMark from '@/components/ui/RayBrandMark.vue'
import RayIcon from '@/components/ui/RayIcon.vue'
import UserAvatar from '@/components/ui/UserAvatar.vue'
import { ADMIN_SECTIONS, adminSection } from '@/constants/admin'
import { useAuthStore } from '@/stores/auth'
import { useUiStore } from '@/stores/ui'

const auth = useAuthStore()
const ui = useUiStore()
const route = useRoute()
const router = useRouter()
const sidebarOpen = ref(false)
const loggingOut = ref(false)
const currentSection = computed(() => adminSection(route.query.tab))

watch(() => route.fullPath, () => { sidebarOpen.value = false })

async function logout() {
  if (loggingOut.value) return
  loggingOut.value = true
  try {
    await auth.logout()
    await router.replace({ name: 'login' })
  } finally {
    loggingOut.value = false
  }
}
</script>

<template>
  <div class="admin-shell" @keydown.esc="sidebarOpen = false">
    <button
      v-if="sidebarOpen"
      class="sidebar-backdrop"
      type="button"
      aria-label="关闭管理导航"
      @click="sidebarOpen = false"
    />
    <aside id="admin-sidebar" class="admin-sidebar" :class="{ open: sidebarOpen }" aria-label="管理端导航">
      <div class="sidebar-head">
        <RayBrandMark compact size="sm" />
        <button class="icon-btn mobile-only" type="button" aria-label="关闭管理导航" @click="sidebarOpen = false">
          <RayIcon name="close" :size="18" />
        </button>
      </div>
      <p class="sidebar-label"><RayIcon name="shield" :size="14" /> 管理端</p>
      <nav class="admin-nav" aria-label="管理功能">
        <RouterLink
          v-for="section in ADMIN_SECTIONS"
          :key="section.id"
          class="nav-item"
          :class="{ active: currentSection.id === section.id }"
          :aria-current="currentSection.id === section.id ? 'page' : undefined"
          :to="{ name: 'admin', query: section.id === 'users' ? {} : { tab: section.id } }"
        >
          <RayIcon :name="section.icon" :size="18" />
          {{ section.label }}
        </RouterLink>
      </nav>
      <footer class="sidebar-foot">
        <div class="account">
          <UserAvatar aria-hidden="true" />
          <div class="account-text">
            <strong class="account-name">{{ auth.displayName }}</strong>
            <span class="account-role">管理员</span>
          </div>
        </div>
        <button class="logout-btn" type="button" :disabled="loggingOut" @click="logout">
          <RayIcon name="power" :size="16" /> {{ loggingOut ? '正在退出…' : '退出登录' }}
        </button>
      </footer>
    </aside>

    <main class="admin-workspace">
      <header class="admin-topbar">
        <div class="topbar-title">
          <button
            class="icon-btn mobile-only"
            type="button"
            aria-label="展开管理导航"
            aria-controls="admin-sidebar"
            :aria-expanded="sidebarOpen"
            @click="sidebarOpen = !sidebarOpen"
          >
            <RayIcon name="menu" :size="18" />
          </button>
          <span>管理端</span><span class="divider">/</span><strong>{{ currentSection.label }}</strong>
        </div>
        <button
          class="icon-btn"
          type="button"
          :aria-label="ui.isDark ? '切换到浅色' : '切换到深色'"
          :title="ui.isDark ? '切换到浅色' : '切换到深色'"
          @click="ui.toggleTheme()"
        >
          <RayIcon :name="ui.isDark ? 'sun' : 'moon'" :size="18" />
        </button>
      </header>
      <div class="workspace-body"><RouterView /></div>
    </main>
  </div>
</template>

<style scoped>
.admin-shell {
  position: relative;
  z-index: var(--z-app);
  display: flex;
  height: 100vh;
  height: 100dvh;
  overflow: hidden;
  background: var(--bg);
}
.admin-sidebar {
  flex: 0 0 240px;
  display: flex;
  flex-direction: column;
  gap: 18px;
  padding: 20px 14px max(16px, var(--safe-bottom));
  background: var(--sidebar-bg);
  border-right: 1px solid var(--border);
}
.sidebar-head, .sidebar-label, .nav-item, .account, .logout-btn, .admin-topbar, .topbar-title {
  display: flex;
  align-items: center;
}
.sidebar-head, .admin-topbar { justify-content: space-between; }
.sidebar-label { gap: 8px; padding: 0 10px; font-size: 12px; color: var(--text-dim); }
.admin-nav { display: grid; gap: 6px; }
.nav-item { gap: 10px; padding: 12px; border-radius: var(--radius-md); font-size: 14px; color: var(--text-muted); }
.nav-item:hover, .icon-btn:hover, .logout-btn:hover { background: var(--hover); }
.nav-item.active { color: var(--accent); background: var(--accent-soft); font-weight: 650; }
.sidebar-foot { margin-top: auto; padding-top: 16px; border-top: 1px solid var(--border); }
.account { gap: 10px; padding: 0 8px 14px; }
.avatar { display: grid; place-items: center; width: 36px; height: 36px; flex: none; border-radius: 50%; background: var(--accent-soft); color: var(--accent); }
.account-text { display: grid; gap: 3px; min-width: 0; }
.account-name { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; font-size: 13px; }
.account-role { font-size: 11px; color: var(--text-dim); }
.logout-btn { gap: 10px; width: 100%; padding: 10px; border-radius: var(--radius-md); font-size: 13px; color: var(--text-muted); }
.admin-workspace { flex: 1; min-width: 0; display: flex; flex-direction: column; overflow: hidden; }
.admin-topbar { flex: none; gap: 12px; padding: 12px 20px; border-bottom: 1px solid var(--border); background: var(--panel-bg); }
.topbar-title { gap: 10px; font-size: 13px; color: var(--text-muted); }
.topbar-title strong { color: var(--text); }
.divider { color: var(--text-dim); }
.icon-btn { display: inline-flex; align-items: center; justify-content: center; width: 34px; height: 34px; border-radius: var(--radius-md); color: var(--text-muted); }
.workspace-body { flex: 1; min-height: 0; display: flex; overflow: hidden; }
.nav-item:focus-visible, .icon-btn:focus-visible, .logout-btn:focus-visible { outline: 2px solid var(--accent); outline-offset: 2px; }
.mobile-only, .sidebar-backdrop { display: none; }
@media (max-width: 860px) {
  .mobile-only { display: inline-flex; }
  .admin-sidebar {
    position: absolute;
    inset: 0 auto 0 0;
    z-index: 2;
    width: min(260px, 85vw);
    padding-left: calc(14px + var(--safe-left));
    visibility: hidden;
    transform: translateX(-100%);
  }
  .admin-sidebar.open { visibility: visible; transform: translateX(0); }
  .sidebar-backdrop { display: block; position: absolute; inset: 0; z-index: 1; background: rgb(0 0 0 / 35%); }
  .admin-topbar { padding: calc(10px + var(--safe-top)) calc(12px + var(--safe-right)) 10px calc(12px + var(--safe-left)); }
}
</style>
