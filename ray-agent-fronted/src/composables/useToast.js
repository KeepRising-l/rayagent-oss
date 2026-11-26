import { reactive, readonly } from 'vue'

/**
 * 轻量全局提示（Toast）
 *
 * 替代原单文件版"面板底部一行提示"：成功 / 失败 / 警告三类，自动消失，可手动关闭。
 * 用法：import { toast } from '@/composables/useToast'
 *      toast.success('登录成功')
 */
const state = reactive({ items: [] })

let seed = 0

function push(kind, message, options = {}) {
  if (!message) return null
  const id = ++seed
  const item = {
    id,
    kind,
    message,
    title: options.title || '',
    duration: options.duration ?? (kind === 'error' ? 4200 : 2800),
  }
  state.items.push(item)
  if (item.duration > 0) {
    setTimeout(() => dismiss(id), item.duration)
  }
  return id
}

function dismiss(id) {
  const index = state.items.findIndex((item) => item.id === id)
  if (index >= 0) state.items.splice(index, 1)
}

export const toast = {
  success: (message, options) => push('success', message, options),
  error: (message, options) => push('error', message, options),
  warning: (message, options) => push('warning', message, options),
  info: (message, options) => push('info', message, options),
  dismiss,
  clear: () => state.items.splice(0, state.items.length),
}

export function useToast() {
  return { toasts: readonly(state).items, toast }
}
