<script setup>
import { computed, watch } from 'vue'
import { useRoute } from 'vue-router'

import AnnouncementPanel from '@/components/admin/AnnouncementPanel.vue'
import FeedbackPanel from '@/components/admin/FeedbackPanel.vue'
import ToolConfigPanel from '@/components/admin/ToolConfigPanel.vue'
import UsageBoard from '@/components/admin/UsageBoard.vue'
import UserTable from '@/components/admin/UserTable.vue'
import RayIcon from '@/components/ui/RayIcon.vue'
import { adminSection } from '@/constants/admin'
import { useAdminStore } from '@/stores/admin'
import { useAuthStore } from '@/stores/auth'

/**
 * 管理端页面（仅 ADMIN）
 *
 * AdminLayout 提供独立管理导航，query.tab 记录当前功能，刷新与后退可恢复。
 */
const admin = useAdminStore()
const auth = useAuthStore()
const route = useRoute()
const section = computed(() => adminSection(route.query.tab))
const activeTab = computed(() => section.value.id)

watch(activeTab, (tab) => {
  admin.usersError = ''
  admin.configError = ''
  admin.announcementsError = ''
  admin.feedbacksError = ''
  admin.usageError = ''
  admin.loadForTab(tab)
}, { immediate: true })
</script>

<template>
  <div class="admin-view">
    <header class="admin-head">
      <div class="head-text">
        <h2 id="admin-section-title" class="head-title"><RayIcon :name="section.icon" :size="18" /> {{ section.label }}</h2>
        <p class="head-sub">
          当前账号：{{ auth.displayName }} · 角色 {{ auth.user?.role || '—' }} · 仅管理员可见
        </p>
      </div>
      <span class="head-badge">ADMIN ONLY</span>
    </header>

    <div v-if="admin.forbidden" class="forbidden" role="alert">
      <RayIcon name="ban" :size="20" />
      <div>
        <strong class="forbidden-title">没有管理端访问权限</strong>
        <p class="forbidden-desc">
          接口返回 403，当前账号不是管理员或登录已失效。请用管理员账号重新登录后再访问本页。
        </p>
      </div>
    </div>

    <template v-else>
      <div class="panels">
        <div
          v-if="activeTab === 'users'"
          id="admin-panel-users"
          role="region"
          aria-labelledby="admin-section-title"
        >
          <UserTable />
        </div>
        <div
          v-else-if="activeTab === 'config'"
          id="admin-panel-config"
          role="region"
          aria-labelledby="admin-section-title"
        >
          <ToolConfigPanel />
        </div>
        <div
          v-else-if="activeTab === 'announcements'"
          id="admin-panel-announcements"
          role="region"
          aria-labelledby="admin-section-title"
        >
          <AnnouncementPanel />
        </div>
        <div
          v-else-if="activeTab === 'feedbacks'"
          id="admin-panel-feedbacks"
          role="region"
          aria-labelledby="admin-section-title"
        >
          <FeedbackPanel />
        </div>
        <div v-else id="admin-panel-usage" role="region" aria-labelledby="admin-section-title">
          <UsageBoard />
        </div>
      </div>
    </template>
  </div>
</template>

<style scoped>
.admin-view {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 18px 20px 28px;
  display: grid;
  gap: 14px;
  align-content: start;
}

.admin-head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}

.head-title {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 17px;
  font-weight: 700;
}

.head-sub {
  margin-top: 4px;
  font-size: 12px;
  color: var(--text-dim);
}

.head-badge {
  padding: 3px 10px;
  border-radius: var(--radius-pill);
  font-size: 10px;
  font-weight: 700;
  letter-spacing: 0.08em;
  color: var(--accent);
  background: var(--accent-soft);
  border: 1px solid color-mix(in srgb, var(--accent) 30%, transparent);
}

.forbidden {
  display: flex;
  align-items: flex-start;
  gap: 12px;
  padding: 16px;
  border-radius: var(--radius-lg);
  border: 1px solid color-mix(in srgb, var(--danger) 32%, transparent);
  background: color-mix(in srgb, var(--danger) 10%, transparent);
  box-shadow: var(--shadow-lv1);
}

.forbidden-title {
  font-size: 14px;
}

.forbidden-desc {
  margin-top: 6px;
  font-size: 13px;
  line-height: 1.7;
  color: var(--text-muted);
}

.panels {
  min-width: 0;
}

.panels > [role='region'] {
  padding: 16px;
  border-radius: var(--radius-lg);
  border: 1px solid var(--border);
  background: var(--panel-bg);
  box-shadow: var(--shadow-lv1);
  animation: ray-fade-in var(--base) both;
}

@media (max-width: 640px) {
  .admin-view {
    padding: 14px calc(12px + var(--safe-right)) calc(22px + var(--safe-bottom))
      calc(12px + var(--safe-left));
  }

  .head-badge {
    display: none;
  }
}
</style>
