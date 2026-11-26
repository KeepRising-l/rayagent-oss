<script setup>
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'

import { authApi } from '@/api/auth'
import RayIcon from '@/components/ui/RayIcon.vue'
import { toast } from '@/composables/useToast'
import { useLlmStore } from '@/stores/llm'

/**
 * 输入框右下角的「模型切换」下拉
 *
 * 为什么做成"改配置"而不是"随请求带模型"：后端 /api/chat/stream 的请求体里没有模型字段，
 * 对话永远是读 sys_user 里存的那份 BYOK 配置（ChatController → getLlmConfigRaw）。
 * 所以这里选完就落库，跟设置页是同一份数据，两边天然不会打架。
 *
 * 为什么 baseUrl 要回传：AuthService.saveLlmConfig 对空 URL 直接抛「请填写 API URL」，
 * 只改模型名也得把当前 baseUrl 带上；apiKey 留空即沿用已存 key（明文不回前端，也不回传）。
 */
const llm = useLlmStore()

const open = ref(false)
const wrapRef = ref(null)
const models = ref([])
const loading = ref(false)
const loaded = ref(false)
const saving = ref(false)

const currentModel = computed(() => llm.model || '未配置模型')
const disabled = computed(() => llm.configured === false)

/**
 * 菜单项 = 当前模型 + 服务端返回的模型列表（去重，当前排第一）。
 * 先塞当前模型是为了：模型列表接口失败时菜单不至于空掉，用户至少能看到自己在用什么。
 */
const options = computed(() => {
  const list = []
  if (llm.model) list.push(llm.model)
  for (const m of models.value) {
    if (m && !list.includes(m)) list.push(m)
  }
  return list
})

/** 拉模型列表：baseUrl/apiKey 都留空 → 后端用已存配置，前端不碰明文 key */
async function loadModels() {
  if (loading.value) return
  loading.value = true
  try {
    const data = await authApi.llmModels({ baseUrl: '', apiKey: '' })
    models.value = data.models || []
    loaded.value = true
  } catch (error) {
    toast.error(error.message || '拉取模型列表失败')
  } finally {
    loading.value = false
  }
}

function toggle() {
  if (disabled.value) return
  open.value = !open.value
  // 懒加载：没打开过就不请求，避免每次进对话页都多打一次接口
  if (open.value && !loaded.value) loadModels()
}

async function pick(model) {
  open.value = false
  if (!model || model === llm.model) return
  saving.value = true
  try {
    const view = await authApi.saveLlmConfig({
      baseUrl: llm.baseUrl,
      apiKey: '',
      model,
    })
    llm.applySaved(view)
    toast.success(`已切换到 ${view.model || model}`)
  } catch (error) {
    toast.error(error.message || '切换模型失败')
  } finally {
    saving.value = false
  }
}

function onDocumentClick(event) {
  if (!open.value) return
  if (wrapRef.value && !wrapRef.value.contains(event.target)) open.value = false
}

function onKeydown(event) {
  if (event.key === 'Escape') open.value = false
}

onMounted(() => {
  document.addEventListener('click', onDocumentClick)
  document.addEventListener('keydown', onKeydown)
})

onBeforeUnmount(() => {
  document.removeEventListener('click', onDocumentClick)
  document.removeEventListener('keydown', onKeydown)
})
</script>

<template>
  <div ref="wrapRef" class="model-picker">
    <button
      class="model-btn"
      type="button"
      :disabled="disabled"
      :aria-expanded="open ? 'true' : 'false'"
      aria-haspopup="menu"
      :aria-label="`当前模型：${currentModel}，点击切换`"
      :title="`当前模型：${currentModel}`"
      @click="toggle"
    >
      <RayIcon name="cpu" :size="13" />
      <span class="model-name">{{ currentModel }}</span>
      <span class="caret" :class="{ up: open }" aria-hidden="true">
        <RayIcon name="chevron-down" :size="11" />
      </span>
    </button>

    <Transition name="pop-up">
      <div v-if="open" class="menu" role="menu" aria-label="选择模型">
        <div class="menu-head">
          <span class="menu-title">选择模型</span>
          <button v-if="!loading" class="refresh" type="button" @click="loadModels">刷新</button>
        </div>

        <p v-if="loading" class="menu-note">正在拉取模型列表…</p>
        <template v-else>
          <button
            v-for="m in options"
            :key="m"
            class="menu-item"
            type="button"
            role="menuitemradio"
            :class="{ active: m === llm.model }"
            :aria-checked="m === llm.model ? 'true' : 'false'"
            :disabled="saving"
            @click="pick(m)"
          >
            <span class="item-label">{{ m }}</span>
            <RayIcon v-if="m === llm.model" class="tick" name="check" :size="13" />
          </button>
          <p class="menu-note">
            列表来自该服务的 /models 接口；没有想要的？去「设置 → 模型服务」直接填模型名。
          </p>
        </template>
      </div>
    </Transition>
  </div>
</template>

<style scoped>
.model-picker {
  position: relative;
  flex: none;
}

.model-btn {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  height: 28px;
  max-width: 190px;
  padding: 0 10px;
  border-radius: var(--radius-pill);
  border: 1px solid var(--border);
  background: var(--bg-2);
  color: var(--text-muted);
  font-size: 11.5px;
  font-weight: 500;
  transition: background var(--fast), color var(--fast), border-color var(--fast);
}

.model-btn:hover:not(:disabled) {
  background: var(--bg-3);
  color: var(--text);
  border-color: color-mix(in srgb, var(--accent) 30%, var(--border));
}

.model-btn:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.model-name {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* caret 外包一层：RayIcon 自身带 translateY 校正，旋转写在外面避免两条 transform 相互覆盖 */
.caret {
  flex: none;
  display: inline-grid;
  place-items: center;
  transition: transform var(--fast);
}

.caret.up {
  transform: rotate(180deg);
}

/* ── 下拉：输入区在页面底部且按钮靠左，菜单向右上弹出避免被视口左边缘或底部裁掉 ── */
.menu {
  position: absolute;
  bottom: calc(100% + 8px);
  left: 0;
  z-index: var(--z-dropdown);
  width: min(268px, calc(100vw - 32px));
  max-height: 320px;
  overflow-y: auto;
  padding: 6px;
  border-radius: var(--radius-lg);
  background: var(--glass-bg-strong);
  border: 1px solid var(--glass-border);
  box-shadow: var(--shadow-lv3);
  -webkit-backdrop-filter: blur(var(--glass-blur)) saturate(var(--glass-saturate));
  backdrop-filter: blur(var(--glass-blur)) saturate(var(--glass-saturate));
}

.menu-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 4px 8px 6px;
}

.menu-title {
  font-size: 11px;
  color: var(--text-dim);
}

.refresh {
  font-size: 11px;
  color: var(--accent);
  background: none;
  border: none;
  padding: 0;
}

.refresh:hover {
  text-decoration: underline;
}

.menu-note {
  font-size: 11px;
  line-height: 1.5;
  color: var(--text-dim);
  padding: 6px 8px;
}

.menu-item {
  width: 100%;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 9px;
  padding: 8px 9px;
  border-radius: var(--radius-md);
  text-align: left;
  color: var(--text-muted);
  transition: background var(--fast), color var(--fast);
}

.menu-item:hover:not(:disabled) {
  background: var(--hover);
  color: var(--text);
}

.menu-item.active {
  background: var(--accent-soft);
  color: var(--accent);
}

.item-label {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 13px;
  font-weight: 600;
}

.tick {
  flex: none;
}

/* 向上弹出：从下方 6px 处淡入，方向与菜单展开方向一致 */
.pop-up-enter-active,
.pop-up-leave-active {
  transition: opacity var(--fast), transform var(--fast);
}

.pop-up-enter-from,
.pop-up-leave-to {
  opacity: 0;
  transform: translateY(6px) scale(0.98);
}

@media (max-width: 640px) {
  .model-btn {
    max-width: 140px;
    padding: 0 8px;
  }
}
</style>
