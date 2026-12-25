<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'

import ModelPicker from '@/components/chat/ModelPicker.vue'
import AttachmentList from '@/components/chat/AttachmentList.vue'
import { toast } from '@/composables/useToast'
import { ATTACHMENT_ACCEPT } from '@/utils/attachments'
import RayIcon from '@/components/ui/RayIcon.vue'
import { scopeLabel } from '@/utils/scopeLabel'
import { useUiStore } from '@/stores/ui'

/**
 * 输入区
 *
 * 为什么用原生 textarea 而不是 RayInput：需要 Enter 发送 / Shift+Enter 换行 / 随内容自适应高度，
 * 这三件事都要直接控制 textarea 的 keydown 与 style.height。
 * 另外中文输入法组词期间（compositionstart → compositionend）绝不能把 Enter 当发送，
 * 否则用户选词按回车就会发出一条半截问题。
 */
const props = defineProps({
  modelValue: { type: String, default: '' },
  streaming: { type: Boolean, default: false },
  /** agent | kb：决定占位文案与检索提示 */
  mode: { type: String, default: 'agent' },
  /** 知识库模式下当前作用域标签，用于提示检索范围 */
  scopeTag: { type: String, default: 'ALL' },
  attachments: { type: Array, default: () => [] },
  attachmentsBusy: Boolean,
  interview: Boolean,
})

const emit = defineEmits(['update:modelValue', 'send', 'steer', 'stop', 'files', 'remove-attachment'])
const ui = useUiStore()

const area = ref(null)
const composing = ref(false)
const uploadOpen = ref(false)
const uploadControl = ref(null)
const uploadAction = ref(null)
const fileInput = ref(null)

function closeUpload(event) {
  if (!uploadControl.value?.contains(event.target)) uploadOpen.value = false
}
async function toggleUpload() {
  uploadOpen.value = !uploadOpen.value
  if (uploadOpen.value) { await nextTick(); uploadAction.value?.focus() }
}
function chooseFiles() {
  uploadOpen.value = false
  fileInput.value?.click()
}
function selectedFiles(event) {
  emit('files', Array.from(event.target.files || []))
  event.target.value = ''
}
onMounted(() => {
  document.addEventListener('click', closeUpload)
})
onBeforeUnmount(() => {
  document.removeEventListener('click', closeUpload)
})

const MAX_HEIGHT = 120

/** 自适应高度：先归零再按 scrollHeight 撑开，超过上限则交给内部滚动 */
function resize() {
  const el = area.value
  if (!el) return
  el.style.height = 'auto'
  el.style.height = `${Math.min(el.scrollHeight, MAX_HEIGHT)}px`
}

watch(
  () => props.modelValue,
  async () => {
    await nextTick()
    resize()
  },
)

const canSend = computed(() => (Boolean(props.modelValue.trim()) || props.attachments.length > 0) && !props.streaming && !props.attachmentsBusy)
const canSteer = computed(() => Boolean(props.modelValue.trim()) && props.streaming && !props.attachmentsBusy)

const placeholder = computed(() => {
  if (props.streaming) return '输入内容可实时引导当前回答方向…'
  return props.mode === 'kb'
    ? `向知识库提问（${scopeLabel(props.scopeTag)}）…`
    // 快捷键说明放在输入框下方那行，这里不重复，避免同一句话出现两次
    : '输入你的问题…'
})

function submit() {
  if (props.streaming) {
    if (!canSteer.value) return
    emit('steer', props.modelValue.trim())
    const el = area.value
    if (el) el.style.height = 'auto'
    return
  }
  if (!canSend.value) return
  emit('send', props.modelValue.trim())
  // 清空与重置高度交给父级改 modelValue，这里立即归位避免闪一下
  const el = area.value
  if (el) el.style.height = 'auto'
}

function onKeydown(event) {
  if (event.key !== 'Enter' || event.shiftKey) return
  if (composing.value || event.isComposing) return
  event.preventDefault()
  submit()
}

/** 供父级在发送后 / 会话切换后重新聚焦 */
function focus() {
  area.value?.focus()
}

defineExpose({ focus })
</script>

<template>
  <div class="composer" @keydown.esc="uploadOpen = false">
    <div class="composer-capsule" :class="{ 'is-dark': ui.isDark, 'is-light': !ui.isDark }">
      <AttachmentList :files="attachments" removable @remove="emit('remove-attachment', $event)" />
      <div class="composer-input">
        <div ref="uploadControl" class="upload-control">
          <button type="button" class="attach-btn" aria-label="添加附件" aria-haspopup="menu" :aria-expanded="uploadOpen" :disabled="streaming" @click="toggleUpload">
            <RayIcon name="plus" :size="23" />
          </button>
          <div v-if="uploadOpen" class="upload-menu" role="menu" aria-label="添加附件菜单">
            <button ref="uploadAction" type="button" role="menuitem" @click="chooseFiles"><RayIcon name="paperclip" :size="19" /> 上传文件</button>
            <p>文档或图片 · 每次最多5个 · 单个10MB</p>
          </div>
          <input ref="fileInput" type="file" class="file-input" :accept="ATTACHMENT_ACCEPT" multiple aria-label="选择上传的文档或图片" @change="selectedFiles" />
        </div>
      <textarea
        ref="area"
        class="area"
        :value="modelValue"
        rows="1"
        :placeholder="placeholder"
        :aria-label="mode === 'kb' ? '向知识库提问' : '向智能问答提问'"
        :maxlength="4000"
        @input="emit('update:modelValue', $event.target.value)"
        @keydown="onKeydown"
        @compositionstart="composing = true"
        @compositionend="composing = false"
      ></textarea>
      </div>

      <div class="composer-foot">
        <div class="foot-left">
          <!-- 模型切换：与设置页共用同一份 BYOK 配置，选完即落库 -->
          <ModelPicker />
          <span v-if="mode === 'kb'" class="scope-pill">
            <RayIcon name="book" :size="12" />
            <span>{{ scopeLabel(scopeTag) }}</span>
          </span>

          <span class="hint">
            <template v-if="streaming">生成中 · Enter 实时引导，或点击停止</template>
            <template v-else>Enter 发送 · Shift + Enter 换行</template>
          </span>
        </div>

        <div class="foot-actions">
          <button
            v-if="streaming"
            type="button"
            class="steer-btn"
            :class="{ active: canSteer }"
            :disabled="!canSteer"
            aria-label="发送实时引导"
            title="发送实时引导 (Enter)"
            @click="submit"
          >
            引导
          </button>
          <button
            v-if="streaming"
            type="button"
            class="send-btn stop"
            aria-label="停止生成"
            title="停止生成"
            @click="emit('stop')"
          >
            <RayIcon name="stop" :size="14" />
          </button>
          <button
            v-if="!streaming"
            type="button"
            class="send-btn"
            :class="{ active: canSend }"
            :disabled="!canSend"
            aria-label="发送消息"
            title="发送消息 (Enter)"
            @click="submit"
          >
            <RayIcon name="send" :size="15" />
          </button>
        </div>
      </div>
    </div>
    <p class="composer-disclaimer">
      RayAgent 可能会提供参考性输出，请结合实际场景核验重要事实。
    </p>
  </div>
</template>

<style scoped>
.composer {
  flex: none;
  padding: 6px 20px 14px;
  max-width: 840px;
  margin: 0 auto;
  width: 100%;
}

.composer-capsule {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 12px 14px 10px 18px;
  border-radius: var(--radius-xl);
  background: var(--input-bg);
  border: 1px solid var(--border-2);
  box-shadow: var(--shadow-lv1);
  transition: border-color var(--fast), box-shadow var(--fast), background var(--fast);
}

.composer-capsule.is-light {
  background: rgba(255, 255, 255, 0.88);
  -webkit-backdrop-filter: blur(12px) saturate(1.1);
  backdrop-filter: blur(12px) saturate(1.1);
}

.composer-capsule.is-dark {
  -webkit-backdrop-filter: blur(14px) saturate(1.2);
  backdrop-filter: blur(14px) saturate(1.2);
  border-color: rgba(148, 163, 184, 0.18);
}

.composer-capsule:focus-within {
  border-color: color-mix(in srgb, var(--accent) 44%, transparent);
  box-shadow: var(--composer-glow);
  background: var(--panel-bg);
}

.composer-input { display: flex; gap: 10px; align-items: flex-start; min-width: 0; }
.upload-control { position: relative; flex: none; }
.attach-btn { display: grid; place-items: center; width: 30px; height: 30px; border-radius: 50%; color: var(--text); }
.attach-btn:hover { background: var(--hover); }
.attach-btn:disabled { opacity: .45; cursor: not-allowed; }
.attach-btn:focus-visible, .upload-menu button:focus-visible { outline: 2px solid var(--accent); outline-offset: 2px; }
.file-input { display: none; }
.upload-menu { position: absolute; bottom: calc(100% + 12px); left: -4px; z-index: var(--z-dropdown, 30); width: min(280px, 78vw); padding: 8px; border: 1px solid var(--border); border-radius: var(--radius-lg); background: var(--panel-bg); box-shadow: var(--shadow-lv2); }
.upload-menu button { display: flex; align-items: center; gap: 12px; width: 100%; padding: 12px; font-size: 14px; border-radius: var(--radius-md); color: var(--text); text-align: left; }
.upload-menu button:hover { background: var(--hover); }
.upload-menu p { padding: 4px 12px 8px; font-size: 11px; line-height: 1.6; color: var(--text-dim); }

.area {
  flex: 1;
  min-width: 0;
  width: 100%;
  max-height: 140px;
  min-height: 26px;
  border: none;
  outline: none;
  resize: none;
  background: transparent;
  font-size: 14.5px;
  line-height: 1.6;
  color: var(--text);
  overflow-y: auto;
}

.area:focus-visible {
  box-shadow: none;
  border-radius: 0;
}

.area::placeholder {
  color: var(--text-dim);
}

.composer-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}

.foot-left {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
  flex: 1;
}

.scope-pill {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  height: 26px;
  padding: 0 9px;
  border-radius: var(--radius-pill);
  background: var(--bg-3);
  color: var(--text-muted);
  font-size: 11px;
  font-weight: 500;
  max-width: 150px;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.hint {
  font-size: 11.5px;
  color: var(--text-dim);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  min-width: 0;
}

.foot-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex: none;
}

.send-btn {
  width: 34px;
  height: 34px;
  border-radius: 50%;
  display: grid;
  place-items: center;
  background: var(--bg-3);
  color: var(--text-dim);
  border: none;
  cursor: pointer;
  transition: all var(--fast);
  flex: none;
}

.send-btn.active {
  background: var(--accent);
  color: var(--accent-contrast);
  box-shadow: 0 2px 8px color-mix(in srgb, var(--accent) 35%, transparent);
}

.send-btn.active:hover {
  background: var(--accent-hover);
  transform: scale(1.05);
}

.send-btn:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}

.send-btn.stop {
  background: color-mix(in srgb, var(--danger) 16%, transparent);
  color: var(--danger);
  border: 1px solid color-mix(in srgb, var(--danger) 35%, transparent);
}

.send-btn.stop:hover {
  background: color-mix(in srgb, var(--danger) 28%, transparent);
  transform: scale(1.05);
}

.steer-btn {
  height: 32px;
  padding: 0 13px;
  border-radius: var(--radius-pill);
  border: 1px solid var(--border);
  background: var(--bg-3);
  color: var(--text-dim);
  font-size: 12.5px;
  font-weight: 600;
  cursor: pointer;
  transition: all var(--fast);
  flex: none;
}

.steer-btn.active {
  background: var(--accent);
  border-color: var(--accent);
  color: var(--accent-contrast);
  box-shadow: 0 2px 8px color-mix(in srgb, var(--accent) 32%, transparent);
}

.steer-btn.active:hover {
  background: var(--accent-hover);
  transform: translateY(-1px);
}

.steer-btn:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}

.composer-disclaimer {
  text-align: center;
  font-size: 11px;
  color: var(--text-dim);
  margin-top: 8px;
  letter-spacing: 0.01em;
}

@media (max-width: 640px) {
  .composer {
    /* 底部让出手势条；横屏时左右也要躲开刘海 */
    padding: 6px calc(10px + var(--safe-right)) max(10px, var(--safe-bottom))
      calc(10px + var(--safe-left));
  }
  .composer-capsule {
    padding: 10px 12px 8px 14px;
    border-radius: 22px;
    gap: 6px;
  }
  /* 手机上键盘占掉小半屏，输入框最多撑到 96px，把高度留给消息 */
  .area {
    max-height: 96px;
  }
  .scope-pill {
    max-width: 110px;
  }
  .hint {
    display: none;
  }
  .send-btn {
    width: 36px;
    height: 36px;
  }
  .composer-disclaimer {
    font-size: 10.5px;
    margin-top: 6px;
  }
}

/* 横屏手机（高度不足 480px）：免责声明纯占地方，直接收起 */
@media (max-height: 480px) {
  .composer-disclaimer {
    display: none;
  }
}
</style>
