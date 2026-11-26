<script setup>
import { nextTick, onBeforeUnmount, ref, useId, watch } from 'vue'

import RayButton from '@/components/ui/RayButton.vue'

/**
 * 二次确认对话框
 *
 * 为什么不用 window.confirm：旧版用它做"禁用用户"确认，但原生弹窗无法跟随深浅色主题、
 * 也无法居中在 Vue 应用内，而且会阻塞渲染线程。这里用自绘弹窗替代，语义上仍是 alertdialog。
 */
const props = defineProps({
  open: Boolean,
  title: { type: String, default: '请确认' },
  message: { type: String, default: '' },
  confirmText: { type: String, default: '确定' },
  cancelText: { type: String, default: '取消' },
  /** danger：不可逆/破坏性操作（如禁用账号），用危险色强化警示 */
  tone: { type: String, default: 'default' },
  loading: Boolean,
})

const emit = defineEmits(['confirm', 'cancel'])

const uid = useId()
/** 焦点先落在对话框容器上：容器 tabindex=-1 可聚焦，且不会一打开就高亮某个按钮 */
const dialogRef = ref(null)
/** 打开前的焦点元素，关闭后还回去，键盘用户不会"被丢回页面开头" */
let lastFocused = null

watch(
  () => props.open,
  async (open) => {
    if (open) {
      lastFocused = document.activeElement
      await nextTick()
      dialogRef.value?.focus?.()
    } else {
      lastFocused?.focus?.()
      lastFocused = null
    }
  },
)

// 卸载时若弹窗还开着，也要把焦点还回去，否则跳转后焦点会落在 body 上
onBeforeUnmount(() => lastFocused?.focus?.())

/**
 * Esc 关闭监听挂在 window 上而不是弹窗元素上：
 * 焦点可能落在对话框内的任意子元素，元素级 keydown 需要冒泡才能收到，
 * 而 window 上监听无论焦点在哪都能兜住。
 */
function onWindowKeydown(event) {
  if (!props.open) return
  if (event.key === 'Escape') {
    event.preventDefault()
    emit('cancel')
  }
}

window.addEventListener('keydown', onWindowKeydown)
onBeforeUnmount(() => window.removeEventListener('keydown', onWindowKeydown))
</script>

<template>
  <Transition name="dialog">
    <div v-if="open" class="dialog-mask" @click.self="emit('cancel')">
      <div
        ref="dialogRef"
        class="dialog glass-strong"
        role="alertdialog"
        aria-modal="true"
        tabindex="-1"
        :aria-labelledby="`${uid}-title`"
        :aria-describedby="`${uid}-desc`"
      >
        <h3 :id="`${uid}-title`" class="dialog-title">{{ title }}</h3>
        <p :id="`${uid}-desc`" class="dialog-desc">{{ message }}</p>
        <div class="dialog-actions">
          <RayButton size="sm" :disabled="loading" @click="emit('cancel')">{{ cancelText }}</RayButton>
          <RayButton
            size="sm"
            :variant="tone === 'danger' ? 'danger' : 'primary'"
            :loading="loading"
            @click="emit('confirm')"
          >
            {{ confirmText }}
          </RayButton>
        </div>
      </div>
    </div>
  </Transition>
</template>

<style scoped>
.dialog-mask {
  position: fixed;
  inset: 0;
  z-index: var(--z-overlay);
  display: grid;
  place-items: center;
  padding: 20px;
  background: color-mix(in srgb, var(--text) 32%, transparent);
}

.dialog {
  width: min(400px, 100%);
  padding: 20px;
  border-radius: var(--radius-lg);
  box-shadow: var(--shadow-lv3);
}

.dialog-title {
  font-size: 15px;
  font-weight: 700;
}

.dialog-desc {
  margin-top: 8px;
  font-size: 13px;
  line-height: 1.7;
  color: var(--text-muted);
}

.dialog-actions {
  margin-top: 18px;
  display: flex;
  justify-content: flex-end;
  gap: 8px;
}

.dialog-enter-active,
.dialog-leave-active {
  transition: opacity var(--base);
}

.dialog-enter-from,
.dialog-leave-to {
  opacity: 0;
}
</style>
