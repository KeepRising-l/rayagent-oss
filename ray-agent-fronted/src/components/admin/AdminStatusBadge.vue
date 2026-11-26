<script setup>
import { computed } from 'vue'

/**
 * 管理端状态徽标
 *
 * 用户状态（ACTIVE/DISABLED）、角色（ADMIN/USER）、公告状态（PUBLISHED/DRAFT）、
 * 用户反馈（SUGGESTION/BUG/NEW/DONE）以及服务密钥来源（OVERRIDE/DEFAULT/UNCONFIGURED）
 * 共用同一套"圆角药丸"视觉。
 */
const props = defineProps({
  /** 后端原始枚举值，未识别时按 muted 样式原样展示，不会丢信息 */
  value: { type: String, default: '' },
})

const MAP = {
  ACTIVE: { text: '正常', tone: 'ok' },
  DISABLED: { text: '已禁用', tone: 'bad' },
  ADMIN: { text: 'ADMIN', tone: 'accent' },
  USER: { text: 'USER', tone: 'muted' },
  PUBLISHED: { text: '已发布', tone: 'ok' },
  DRAFT: { text: '草稿', tone: 'muted' },
  SUGGESTION: { text: '功能建议', tone: 'accent' },
  BUG: { text: '缺陷反馈', tone: 'bad' },
  NEW: { text: '待处理', tone: 'accent' },
  DONE: { text: '已处理', tone: 'ok' },
  OVERRIDE: { text: '管理端覆盖', tone: 'accent' },
  DEFAULT: { text: '环境变量默认', tone: 'ok' },
  UNCONFIGURED: { text: '未配置密钥', tone: 'bad' },
}

const meta = computed(() => {
  const key = String(props.value || '').toUpperCase()
  return MAP[key] || { text: key || '—', tone: 'muted' }
})
</script>

<template>
  <span class="badge" :class="meta.tone">{{ meta.text }}</span>
</template>

<style scoped>
.badge {
  display: inline-flex;
  align-items: center;
  padding: 2px 9px;
  border-radius: var(--radius-pill);
  font-size: 11px;
  font-weight: 600;
  line-height: 18px;
  white-space: nowrap;
  border: 1px solid transparent;
}

.ok {
  color: var(--ok);
  background: color-mix(in srgb, var(--ok) 14%, transparent);
  border-color: color-mix(in srgb, var(--ok) 32%, transparent);
}

.bad {
  color: var(--danger);
  background: color-mix(in srgb, var(--danger) 14%, transparent);
  border-color: color-mix(in srgb, var(--danger) 32%, transparent);
}

.accent {
  color: var(--accent);
  background: var(--accent-soft);
  border-color: color-mix(in srgb, var(--accent) 30%, transparent);
}

.muted {
  color: var(--text-muted);
  background: var(--hover);
  border-color: var(--border-2);
}
</style>
