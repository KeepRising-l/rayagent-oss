<script setup>
import { nextTick, onBeforeUnmount, onMounted, ref } from 'vue'

import RayButton from '@/components/ui/RayButton.vue'

/**
 * 写回知识库确认框（F-52）
 *
 * 旧版是用 confirm() 直接问一句；这里改成小对话框，是因为「标题 / 标签」会直接决定
 * 这份笔记以后能不能被检索到（标签即检索作用域），只给一个是/否太草率。
 */
const props = defineProps({
  /** 默认标题（通常取当前问题） */
  defaultTitle: { type: String, default: '' },
  /** 可选的标签建议 */
  tagOptions: { type: Array, default: () => [] },
  /** 默认标签（沿用当前会话作用域） */
  defaultTag: { type: String, default: '' },
  /** 待写入的正文（Markdown），只读展示 */
  content: { type: String, default: '' },
  /** 可追加的已有文档 */
  documents: { type: Array, default: () => [] },
  saving: { type: Boolean, default: false },
})

const emit = defineEmits(['close', 'save'])

const title = ref(props.defaultTitle ? props.defaultTitle.slice(0, 40) : '')
const tag = ref(props.defaultTag && props.defaultTag !== 'ALL' ? props.defaultTag : '')
const mode = ref(props.documents.length ? 'APPEND' : 'NEW')
const documentId = ref(props.documents.length ? String(props.documents[0].id) : '')
const titleInput = ref(null)

function save() {
  if (mode.value === 'APPEND' && !documentId.value) return
  const name = title.value.trim() || '未命名笔记'
  emit('save', {
    mode: mode.value,
    documentId: mode.value === 'APPEND' ? Number(documentId.value) : null,
    title: name,
    tag: tag.value.trim(),
    content: props.content,
  })
}

function onKeydown(event) {
  if (event.key === 'Escape') emit('close')
}

onMounted(async () => {
  document.addEventListener('keydown', onKeydown)
  await nextTick()
  // 打开即聚焦标题，键盘用户不用 Tab 找输入框
  titleInput.value?.focus()
})

onBeforeUnmount(() => document.removeEventListener('keydown', onKeydown))
</script>

<template>
  <div class="overlay" @click.self="emit('close')">
    <div class="dialog glass-strong" role="dialog" aria-modal="true" aria-labelledby="kb-write-title">
      <h3 id="kb-write-title" class="dialog-title">写入知识库</h3>
      <p class="dialog-sub">选择已有文档会保留原文档 ID；只有选择“新建文档”时才会新增一篇。</p>

      <label class="field">
        <span class="field-label">写入方式</span>
        <select v-model="mode">
          <option value="NEW">新建文档</option>
          <option v-if="documents.length" value="APPEND">追加到已有文档</option>
        </select>
      </label>

      <label v-if="mode === 'APPEND'" class="field">
        <span class="field-label">目标文档</span>
        <select v-model="documentId">
          <option value="" disabled>请选择要追加的文档</option>
          <option v-for="doc in documents" :key="doc.id" :value="String(doc.id)">
            {{ doc.title || doc.fileName || `文档 #${doc.id}` }}
          </option>
        </select>
      </label>

      <label class="field">
        <span class="field-label">标题</span>
        <input ref="titleInput" v-model="title" type="text" maxlength="60" placeholder="给这份笔记起个名字" />
      </label>

      <label class="field">
        <span class="field-label">标签（决定检索作用域，可留空）</span>
        <input v-model="tag" type="text" maxlength="30" list="kb-write-tags" placeholder="例如：Java / 面试八股" />
        <datalist id="kb-write-tags">
          <option v-for="item in tagOptions" :key="item.tag" :value="item.tag"></option>
        </datalist>
      </label>

      <div class="preview">
        <span class="field-label">正文预览</span>
        <p class="preview-body">{{ content.slice(0, 240) }}{{ content.length > 240 ? '…' : '' }}</p>
      </div>

      <div class="dialog-foot">
        <RayButton size="sm" @click="emit('close')">取消</RayButton>
        <RayButton size="sm" variant="primary" :loading="saving" @click="save">
          {{ saving ? '写入中…' : '确认写入' }}
        </RayButton>
      </div>
    </div>
  </div>
</template>

<style scoped>
.overlay {
  position: fixed;
  inset: 0;
  z-index: var(--z-overlay);
  display: grid;
  place-items: center;
  padding: 20px;
  background: color-mix(in srgb, var(--bg) 55%, transparent);
  backdrop-filter: blur(3px);
  animation: ray-fade-in var(--fast) both;
}

.dialog {
  width: min(520px, 100%);
  display: grid;
  gap: 12px;
  padding: 20px;
  border-radius: var(--radius-lg);
  border-color: var(--border-2);
  box-shadow: var(--shadow-lv3);
  animation: ray-pop var(--base) both;
}

.dialog-title {
  font-size: 16px;
  font-weight: 650;
}

.dialog-sub {
  font-size: 12.5px;
  color: var(--text-muted);
  line-height: 1.6;
}

.field {
  display: grid;
  gap: 5px;
}

.field-label {
  font-size: 12px;
  color: var(--text-muted);
}

.field input,
.field select {
  height: 38px;
  padding: 0 12px;
  border-radius: var(--radius-md);
  border: 1px solid var(--border-2);
  background: var(--input-bg);
  font-size: 13.5px;
}

.field input:focus,
.field select:focus {
  outline: none;
  border-color: var(--accent);
  box-shadow: var(--focus-ring);
}

.preview {
  display: grid;
  gap: 5px;
}

.preview-body {
  max-height: 120px;
  overflow-y: auto;
  padding: 8px 10px;
  border-radius: var(--radius-md);
  border: 1px solid var(--border);
  background: var(--code-bg);
  font-size: 12.5px;
  line-height: 1.6;
  color: var(--text-muted);
  white-space: pre-wrap;
}

.dialog-foot {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
}

@media (max-width: 640px) {
  .overlay {
    padding: 12px calc(12px + var(--safe-right)) calc(12px + var(--safe-bottom))
      calc(12px + var(--safe-left));
  }

  /* 键盘弹起后可视高度骤减：对话框自己滚，别把「确认写入」顶出屏幕 */
  .dialog {
    max-height: calc(100dvh - 24px);
    overflow-y: auto;
    padding: 16px;
  }

  .preview-body {
    max-height: 88px;
  }

  .field input,
  .field select {
    height: 42px;
  }

  .dialog-foot .ray-btn {
    flex: 1;
  }
}
</style>
