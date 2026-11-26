<script setup>
import { nextTick, ref, watch } from 'vue'

import { useConfirm } from '@/composables/useConfirm'

/**
 * 确认框宿主（替代 window.confirm）
 *
 * 任何视图都可以 askConfirm()，但宿主只需渲染一份 —— 现在挂在 AppLayout（全局壳层），
 * 和分片抽屉一样属于"全局宿主"。
 *
 * ⚠️ 这里曾经挂着"挂在知识库视图里"：知识库页被拆进侧边栏后没人再渲染这个宿主，
 * 于是 askConfirm() 的 Promise 永远不 resolve，点删除会静默无反应（无报错、无请求）。
 * 教训：**依赖宿主的全局 composable，宿主必须挂在不会随页面销毁的位置**。
 * 打开时把焦点移到主按钮，Esc 取消 / Enter 确认都走 keydown，键盘全程可达。
 */
const { state, resolve } = useConfirm()
const primaryRef = ref(null)
const cancelRef = ref(null)

watch(
  () => state.open,
  async (open) => {
    if (!open) return
    await nextTick()
    // 危险确认的默认焦点落在安全侧（取消）：焦点落点就是 Enter 的默认动作，
    // 删除类对话框不能让回车直达删除
    if (state.danger) cancelRef.value?.focus()
    else primaryRef.value?.focus()
  },
)
</script>

<template>
  <Teleport to="body">
    <div
      v-if="state.open"
      class="mask"
      role="presentation"
      @click.self="resolve(false)"
      @keydown.esc.stop.prevent="resolve(false)"
    >
      <div class="dialog glass-strong" role="alertdialog" aria-modal="true" aria-labelledby="ray-confirm-title">
        <h3 id="ray-confirm-title" class="title">{{ state.title }}</h3>
        <p class="message">{{ state.message }}</p>
        <div class="actions">
          <button ref="cancelRef" class="btn ghost" type="button" @click="resolve(false)">
            {{ state.cancelText }}
          </button>
          <button
            ref="primaryRef"
            class="btn"
            :class="state.danger ? 'danger' : 'primary'"
            type="button"
            @click="resolve(true)"
          >
            {{ state.confirmText }}
          </button>
        </div>
      </div>
    </div>
  </Teleport>
</template>

<style scoped>
.mask {
  position: fixed;
  inset: 0;
  z-index: var(--z-overlay);
  display: grid;
  place-items: center;
  padding: var(--space-6);
  background: color-mix(in srgb, var(--text) 42%, transparent);
  animation: ray-fade-in var(--fast) both;
}

.dialog {
  width: 100%;
  max-width: 420px;
  padding: var(--space-5);
  border-radius: var(--radius-lg);
  box-shadow: var(--shadow-lv3);
  animation: ray-pop var(--base) both;
}

.title {
  font-size: 15px;
  font-weight: 650;
}

.message {
  margin-top: var(--space-2);
  font-size: 13px;
  line-height: 1.7;
  color: var(--text-muted);
}

.actions {
  margin-top: var(--space-5);
  display: flex;
  justify-content: flex-end;
  gap: var(--space-2);
}

.btn {
  height: 36px;
  padding: 0 16px;
  border-radius: var(--radius-md);
  border: 1px solid var(--border-2);
  background: var(--input-bg);  font-size: 13px;
  transition: background var(--fast), border-color var(--fast), color var(--fast);
}

.btn:hover {
  border-color: var(--border-strong);
}

.ghost {
  color: var(--text-muted);
  background: transparent;
}

.ghost:hover {
  background: var(--hover);
  color: var(--text);
}

.primary {
  background: var(--accent);
  border-color: var(--accent);
  color: var(--accent-contrast);
  font-weight: 600;
}

.primary:hover {
  background: var(--accent-hover);
}

.danger {
  background: color-mix(in srgb, var(--danger) 14%, transparent);
  border-color: color-mix(in srgb, var(--danger) 40%, transparent);
  color: var(--danger);
  font-weight: 600;
}

.danger:hover {
  background: color-mix(in srgb, var(--danger) 22%, transparent);
}

/* ── 手机端：按钮撑满一行，手指好按；同时让出安全区 ── */
@media (max-width: 640px) {
  .mask {
    padding: 16px calc(16px + var(--safe-right)) calc(16px + var(--safe-bottom))
      calc(16px + var(--safe-left));
  }

  .dialog {
    max-height: calc(100dvh - 32px);
    overflow-y: auto;
  }

  .actions {
    gap: 10px;
  }

  .btn {
    flex: 1;
    height: 40px;
  }
}
</style>
