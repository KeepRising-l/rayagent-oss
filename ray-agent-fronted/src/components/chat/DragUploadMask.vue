<script setup>
import { computed } from 'vue'

import RayIcon from '@/components/ui/RayIcon.vue'
import { isDocumentScope } from '@/utils/scopeLabel'

const props = defineProps({
  visible: { type: Boolean, default: false },
  mode: { type: String, default: 'agent' },
  scopeTag: { type: String, default: 'ALL' },
  isInterview: { type: Boolean, default: false },
  fileCount: { type: Number, default: 0 },
})

const isKb = computed(() => props.mode === 'kb')
const activeScopeTag = computed(() => {
  const raw = String(props.scopeTag || '').trim()
  if (!raw || raw === 'ALL' || isDocumentScope(raw)) return ''
  return raw
})

const badgeLabel = computed(() => (isKb.value ? '知识库入库' : '对话附件'))

const titleText = computed(() => {
  const countPrefix = props.fileCount > 1 ? `这 ${props.fileCount} 份` : ''
  if (isKb.value) {
    return `松手将${countPrefix}笔记导入知识库`
  }
  return `松手将${countPrefix}文件添加到当前对话`
})

const targetHint = computed(() => {
  if (!isKb.value) {
    return '作为本次提问的上下文附件，支持文档与图片混合提问'
  }
  if (props.isInterview || isDocumentScope(props.scopeTag)) {
    return '将独立导入个人知识库（解析并向量化），不会打断当前会话'
  }
  if (activeScopeTag.value) {
    return `将自动打上标签「${activeScopeTag.value}」，解析分块后立即可检索`
  }
  return '将自动分块并向量化入库，完成后可在左侧「文档」面板查看与检索'
})

const formats = computed(() =>
  isKb.value ? ['PDF', 'DOCX', 'TXT', 'MD'] : ['PDF', 'Word', 'TXT', 'MD', '图片'],
)

const limitText = computed(() =>
  isKb.value ? '单文件上限 20 MB · 支持同名覆盖确认' : '每次最多 5 个 · 单文件上限 10 MB',
)
</script>

<template>
  <Teleport to="body">
    <Transition name="ray-drag">
      <div v-if="visible" class="drag-mask" aria-hidden="true">
        <div class="drop-card">
          <div class="drop-glow" />

          <div class="drop-badge">
            <RayIcon :name="isKb ? 'book-plus' : 'paperclip'" :size="13" />
            <span>{{ badgeLabel }}</span>
            <span v-if="isKb && activeScopeTag" class="scope-chip">
              <RayIcon name="tag" :size="11" />
              {{ activeScopeTag }}
            </span>
          </div>

          <div class="drop-icon-ring">
            <div class="drop-icon-inner">
              <RayIcon :name="isKb ? 'upload' : 'sparkles'" :size="28" />
            </div>
          </div>

          <h3 class="drop-title">{{ titleText }}</h3>
          <p class="drop-desc">{{ targetHint }}</p>

          <div class="drop-meta">
            <div class="format-list">
              <span v-for="fmt in formats" :key="fmt" class="format-pill">{{ fmt }}</span>
            </div>
            <span class="limit-text">{{ limitText }}</span>
          </div>
        </div>
      </div>
    </Transition>
  </Teleport>
</template>

<style scoped>
.drag-mask {
  position: fixed;
  inset: 0;
  z-index: var(--z-toast, 120);
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 24px;
  cursor: copy;
  pointer-events: none;
  background: color-mix(in srgb, var(--bg) 68%, transparent);
  -webkit-backdrop-filter: blur(var(--glass-blur, 10px)) saturate(var(--glass-saturate, 1.25));
  backdrop-filter: blur(var(--glass-blur, 10px)) saturate(var(--glass-saturate, 1.25));
}

.drop-card {
  position: relative;
  overflow: hidden;
  display: flex;
  flex-direction: column;
  align-items: center;
  text-align: center;
  width: min(460px, 100%);
  padding: 34px 28px 28px;
  border-radius: var(--radius-xl, 28px);
  background: var(--glass-bg-strong);
  border: 2px dashed color-mix(in srgb, var(--accent) 48%, transparent);
  box-shadow: var(--shadow-lv3);
}

.drop-glow {
  position: absolute;
  inset: -40% -20% auto;
  height: 180px;
  background: var(--gemini-gradient);
  opacity: 0.12;
  filter: blur(42px);
  pointer-events: none;
}

.drop-badge {
  position: relative;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 5px 12px;
  border-radius: var(--radius-pill);
  background: var(--accent-soft);
  color: var(--accent);
  font-size: 12px;
  font-weight: 600;
  border: 1px solid color-mix(in srgb, var(--accent) 22%, transparent);
}

.scope-chip {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  padding-left: 6px;
  margin-left: 2px;
  border-left: 1px solid color-mix(in srgb, var(--accent) 28%, transparent);
}

.drop-icon-ring {
  position: relative;
  margin-top: 20px;
  padding: 2px;
  border-radius: 22px;
  background: var(--gemini-gradient);
  box-shadow: var(--composer-glow);
}

.drop-icon-inner {
  width: 62px;
  height: 62px;
  border-radius: 20px;
  display: grid;
  place-items: center;
  background: var(--panel-bg);
  color: var(--accent);
}

.drop-title {
  position: relative;
  margin: 18px 0 0;
  font-size: 19px;
  font-weight: 600;
  line-height: 1.4;
  color: var(--text);
}

.drop-desc {
  position: relative;
  margin: 8px 0 0;
  font-size: 13.5px;
  line-height: 1.6;
  color: var(--text-muted);
  max-width: 360px;
}

.drop-meta {
  position: relative;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 8px;
  margin-top: 20px;
  padding-top: 16px;
  width: 100%;
  border-top: 1px solid var(--border);
}

.format-list {
  display: flex;
  flex-wrap: wrap;
  justify-content: center;
  gap: 6px;
}

.format-pill {
  padding: 2px 9px;
  border-radius: var(--radius-pill);
  background: var(--bg-3);
  color: var(--text-muted);
  font-size: 11px;
  font-weight: 600;
  letter-spacing: 0.03em;
}

.limit-text {
  font-size: 12px;
  color: var(--text-dim);
}

.ray-drag-enter-active,
.ray-drag-leave-active {
  transition: opacity 160ms var(--ease);
}

.ray-drag-enter-active .drop-card,
.ray-drag-leave-active .drop-card {
  transition: transform 180ms var(--ease), opacity 160ms var(--ease);
}

.ray-drag-enter-from,
.ray-drag-leave-to {
  opacity: 0;
}

.ray-drag-enter-from .drop-card,
.ray-drag-leave-to .drop-card {
  transform: scale(0.96);
  opacity: 0;
}
</style>
