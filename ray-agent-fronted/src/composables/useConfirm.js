import { reactive } from 'vue'

/**
 * 轻量确认框
 *
 * 为什么不用 window.confirm：旧版 index.html 全用 confirm/alert，
 * 浏览器原生弹窗会阻塞渲染、样式无法跟随主题，也不能解释「覆盖会保留文档 ID」这类后果。
 * 这里做成全局单例状态 + 一个 RayConfirmDialog 宿主，视图里 await 即可。
 */
const state = reactive({
  open: false,
  title: '请确认',
  message: '',
  confirmText: '确定',
  cancelText: '取消',
  danger: false,
  _resolve: null,
})

function settle(value) {
  const resolve = state._resolve
  state._resolve = null
  state.open = false
  if (resolve) resolve(value)
}

export function askConfirm({
  title = '请确认',
  message = '',
  confirmText = '确定',
  cancelText = '取消',
  danger = false,
} = {}) {
  // 上一个确认框还没关就再来一个：先把旧的按取消结算，避免 Promise 永久挂起
  if (state._resolve) settle(false)
  state.title = title
  state.message = message
  state.confirmText = confirmText
  state.cancelText = cancelText
  state.danger = danger
  state.open = true
  return new Promise((resolve) => {
    state._resolve = resolve
  })
}

export function useConfirm() {
  return {
    state,
    confirm: askConfirm,
    resolve: settle,
  }
}
