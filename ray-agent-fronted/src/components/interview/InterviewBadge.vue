<script setup>
/**
 * 状态徽标
 *
 * 为什么单独抽出来：面试状态（进行中/已完成/失败）和报告状态在横幅、记录列表、
 * 报告页三处出现，颜色语义必须一致，抽成组件后只需维护一处映射。
 */
defineProps({
  /** ok | warn | bad | muted */
  tone: { type: String, default: 'muted' },
})
</script>

<template>
  <span class="badge" :class="tone"><slot /></span>
</template>

<style scoped>
.badge {
  display: inline-flex;
  align-items: center;
  padding: 2px 8px;
  border-radius: var(--radius-pill);
  font-size: 11px;
  font-weight: 600;
  white-space: nowrap;
}

.ok {
  background: color-mix(in srgb, var(--ok) 15%, transparent);
  color: var(--ok);
}

.warn {
  background: color-mix(in srgb, var(--warn) 15%, transparent);
  color: var(--warn);
}

.bad {
  background: color-mix(in srgb, var(--danger) 15%, transparent);
  color: var(--danger);
}

.muted {
  background: var(--hover);
  color: var(--text-dim);
}
</style>
