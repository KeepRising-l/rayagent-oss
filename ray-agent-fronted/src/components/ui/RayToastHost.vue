<script setup>
import RayIcon from '@/components/ui/RayIcon.vue'
import { useToast } from '@/composables/useToast'

const { toasts, toast } = useToast()

/**
 * kind → RayIcon 语义名
 *
 * 这里存的是语义名而不是字符：图标由模板里的 <RayIcon> 渲染成 SVG，
 * 原来的字符方案（对勾 / 叹号 / 字母 i）在不同字体下字形与基线都不一致。
 */
const ICONS = { success: 'check', error: 'alert', warning: 'alert', info: 'info' }
</script>

<template>
  <div class="toast-host" role="status" aria-live="polite">
    <TransitionGroup name="toast">
      <div v-for="item in toasts" :key="item.id" class="toast" :class="item.kind">
        <span class="toast-icon" aria-hidden="true">
          <RayIcon :name="ICONS[item.kind] || 'info'" :size="12" />
        </span>
        <div class="toast-body">
          <div v-if="item.title" class="toast-title">{{ item.title }}</div>
          <div class="toast-message">{{ item.message }}</div>
        </div>
        <button class="toast-close" type="button" aria-label="关闭提示" @click="toast.dismiss(item.id)">
          <RayIcon name="close" :size="14" />
        </button>
      </div>
    </TransitionGroup>
  </div>
</template>

<style scoped>
.toast-host {
  position: fixed;
  top: 18px;
  right: 18px;
  z-index: var(--z-toast);
  display: flex;
  flex-direction: column;
  gap: 10px;
  max-width: min(360px, calc(100vw - 36px));
  pointer-events: none;
}

.toast {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  padding: 12px 14px;
  border-radius: var(--radius-md);
  background: var(--glass-bg-strong);
  border: 1px solid var(--glass-border);
  box-shadow: var(--shadow-lv3);
  -webkit-backdrop-filter: blur(var(--glass-blur)) saturate(var(--glass-saturate));
  backdrop-filter: blur(var(--glass-blur)) saturate(var(--glass-saturate));
  pointer-events: auto;
}

.toast-icon {
  flex: none;
  width: 20px;
  height: 20px;
  border-radius: 50%;
  display: grid;
  place-items: center;
  color: var(--accent-contrast);
  background: var(--accent);
}

.toast.success .toast-icon { background: var(--ok); }
.toast.error .toast-icon { background: var(--danger); }
.toast.warning .toast-icon { background: var(--warn); }

.toast-body { flex: 1; min-width: 0; }
.toast-title { font-size: 13px; font-weight: 650; }
.toast-message { font-size: 13px; color: var(--text); line-height: 1.55; word-break: break-word; }

.toast-close {
  flex: none;
  display: grid;
  place-items: center;
  color: var(--text-dim);
  padding: 2px 4px;
  border-radius: var(--radius-sm);
}

.toast-close:hover { color: var(--text); background: var(--hover); }

.toast-enter-active,
.toast-leave-active { transition: all var(--base); }
.toast-enter-from { opacity: 0; transform: translateX(24px) scale(0.96); }
.toast-leave-to { opacity: 0; transform: translateX(24px); }
</style>
