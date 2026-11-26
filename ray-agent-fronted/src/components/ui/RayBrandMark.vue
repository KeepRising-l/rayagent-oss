<script setup>
/**
 * 品牌标识：纯几何 Ray 光束折射印记 + 衬线字标（无图片依赖，深浅色自适应）
 */
defineProps({
  compact: Boolean,
  size: { type: String, default: 'md' },
})
</script>

<template>
  <div class="brand" :class="[size, { compact }]">
    <span class="brand-mark" aria-hidden="true">
      <svg viewBox="0 0 24 24" fill="none">
        <path
          d="M5 19L12.5 4.5L19.5 11.5L5 19Z"
          stroke="currentColor"
          stroke-width="1.65"
          stroke-linejoin="round"
        />
        <path
          d="M12.5 4.5V13.8L19.5 11.5"
          stroke="var(--accent)"
          stroke-width="1.5"
          stroke-linejoin="round"
        />
        <path
          d="M15.8 3.6L20.4 3.6M20.4 3.6L20.4 8.2M15 9L20.4 3.6"
          stroke="var(--accent)"
          stroke-width="1.5"
          stroke-linecap="round"
          stroke-linejoin="round"
        />
      </svg>
    </span>
    <div class="brand-text">
      <div class="brand-line">
        <span class="brand-title">RayAgent</span>
        <span v-if="!compact" class="brand-sub-tag">WORKBENCH</span>
      </div>
      <div v-if="!compact" class="brand-sub">知识库 · 智能问答 · 模拟面试</div>
    </div>
  </div>
</template>

<style scoped>
.brand {
  display: flex;
  align-items: center;
  gap: 10px;
  min-width: 0;
}

.brand-mark {
  flex: none;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border-radius: 7px;
  background: var(--bg-2);
  color: var(--text);
  border: 1px solid var(--border-2);
}

.brand-mark svg {
  width: 68%;
  height: 68%;
}

.md .brand-mark { width: 32px; height: 32px; }
.sm .brand-mark { width: 28px; height: 28px; border-radius: 6px; }
.lg .brand-mark { width: 42px; height: 42px; border-radius: 9px; }

.brand-text { min-width: 0; }

.brand-line {
  display: flex;
  align-items: baseline;
  gap: 8px;
  flex-wrap: wrap;
}

.brand-title {
  font-family: var(--font-serif);
  font-size: 17px;
  font-weight: 600;
  letter-spacing: -0.025em;
  color: var(--text);
}

.sm .brand-title { font-size: 15px; }
.lg .brand-title { font-size: 21px; }

.brand-sub-tag {
  font-family: var(--mono);
  font-size: 9.5px;
  font-weight: 600;
  letter-spacing: 0.09em;
  color: var(--text-dim);
}

.brand-sub {
  font-size: 11px;
  color: var(--text-dim);
  margin-top: 2px;
}
</style>
