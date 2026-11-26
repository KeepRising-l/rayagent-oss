<script setup>
/**
 * 基础按钮
 * variant: default | primary | ghost | danger | brand
 * size: sm | md | lg
 */
defineProps({
  variant: { type: String, default: 'default' },
  size: { type: String, default: 'md' },
  type: { type: String, default: 'button' },
  block: Boolean,
  loading: Boolean,
  disabled: Boolean,
})
</script>

<template>
  <button
    :type="type"
    class="ray-btn"
    :class="[variant, size, { block, 'is-loading': loading }]"
    :disabled="disabled || loading"
    :aria-busy="loading ? 'true' : 'false'"
  >
    <span v-if="loading" class="spinner" aria-hidden="true"></span>
    <span class="ray-btn-slot"><slot /></span>
  </button>
</template>

<style scoped>
.ray-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 8px;
  border-radius: var(--radius-md);
  border: 1px solid var(--border-2);
  background: var(--input-bg);
  color: var(--text);
  font-weight: 500;
  white-space: nowrap;
  transition: background var(--fast), border-color var(--fast), color var(--fast), transform var(--fast),
    box-shadow var(--fast);
}

.ray-btn:hover:not(:disabled) {
  background: var(--hover);
  border-color: var(--border-strong);
}

.ray-btn:active:not(:disabled) {
  transform: translateY(1px);
}

.ray-btn:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

/* 尺寸 */
.sm { height: 30px; padding: 0 10px; font-size: 12px; }
.md { height: 38px; padding: 0 14px; font-size: 13px; }
.lg { height: 46px; padding: 0 18px; font-size: 15px; border-radius: var(--radius-md); }

.block { width: 100%; }

/* 变体 */
.primary {
  background: var(--text);
  border-color: var(--text);
  color: var(--bg);
  font-weight: 600;
  box-shadow: 0 1px 2px rgba(20, 20, 19, 0.08);
}

.primary:hover:not(:disabled) {
  background: color-mix(in srgb, var(--text) 86%, var(--accent));
  border-color: color-mix(in srgb, var(--text) 86%, var(--accent));
}

.brand {
  background: var(--accent-soft);
  border-color: color-mix(in srgb, var(--accent) 34%, transparent);
  color: var(--accent);
  font-weight: 600;
}

.brand:hover:not(:disabled) {
  background: color-mix(in srgb, var(--accent) 20%, transparent);
}

.ghost {
  background: transparent;
  border-color: transparent;
  color: var(--text-muted);
}

.ghost:hover:not(:disabled) {
  background: var(--hover);
  color: var(--text);
}

.danger {
  background: color-mix(in srgb, var(--danger) 12%, transparent);
  border-color: color-mix(in srgb, var(--danger) 35%, transparent);
  color: var(--danger);
}

.danger:hover:not(:disabled) {
  background: color-mix(in srgb, var(--danger) 20%, transparent);
}

.spinner {
  width: 14px;
  height: 14px;
  border-radius: 50%;
  border: 2px solid currentColor;
  border-top-color: transparent;
  animation: ray-spin 0.7s linear infinite;
}

.is-loading .ray-btn-slot {
  opacity: 0.85;
}

/**
 * slot 内容走 inline-flex：按钮里经常是「图标 + 文字」，
 * 而这层 span 在 inline-flex 的按钮里被块化，RayIcon 又是 display:block，
 * 裸写会变成"图标一行、文字一行"（在 30px 高的按钮里直接溢出）。
 * 统一在这里兜住，调用方就不必每处再包一层。
 */
.ray-btn-slot {
  display: inline-flex;
  align-items: center;
  gap: 5px;
}
</style>
