<script setup>
import { computed, onBeforeUnmount, ref, watch } from 'vue'

import CitationList from '@/components/chat/CitationList.vue'
import AttachmentList from '@/components/chat/AttachmentList.vue'
import ExecutionTracePanel from '@/components/chat/ExecutionTracePanel.vue'
import ContentBlocks from '@/components/chat/blocks/ContentBlocks.vue'
import { readableContent } from '@/utils/contentBlocks'
import { useChatStore } from '@/stores/chat'
import RayIcon from '@/components/ui/RayIcon.vue'
import UserAvatar from '@/components/ui/UserAvatar.vue'
import { useAssistantStore } from '@/stores/assistant'
import { toast } from '@/composables/useToast'

/**
 * 单条消息气泡
 *
 * 关键性能点：组件只接收自己那一条 message，流式增量只会让「正在流式的那一条」重渲染，
 * 历史气泡因为 props 未变会命中缓存。
 */
const props = defineProps({
  message: { type: Object, required: true },
  /** 未命中双出口是否正在切换中 */
  transferring: { type: Boolean, default: false },
  /** 写回知识库是否进行中 */
  writing: { type: Boolean, default: false },
  /** 发送该消息时的模式：只有智能问答的回答才提供「写入知识库」 */
  mode: { type: String, default: 'agent' },
  /** 全局流式进行中：重试按钮的忙碌态 */
  retrying: { type: Boolean, default: false },
})

const emit = defineEmits(['open-citation', 'retry-full', 'transfer-agent', 'write-kb', 'retry'])
const assistant = useAssistantStore()

function submitQuiz(blockId, optionId) {
  return useChatStore().submitQuiz(props.message, blockId, optionId)
}

const isUser = computed(() => props.message.role === 'user')
const isSystem = computed(() => props.message.role === 'system')
const isAssistant = computed(() => props.message.role === 'assistant')
const showThinking = computed(() => Boolean(props.message.loading && !props.message.content))
const showCitations = computed(
  () =>
    isAssistant.value &&
    ((Array.isArray(props.message.citations) && props.message.citations.length > 0) ||
      Boolean(props.message.miss)),
)
/** 只有智能问答的完整回答才值得写回知识库（知识库模式的回答来自库本身） */
const canWriteBack = computed(
  () =>
    isAssistant.value &&
    !props.message.streaming &&
    !props.message.error &&
    String(props.message.content || '').trim().length > 0 &&
    props.mode !== 'kb',
)

/** 思考计时 */
const seconds = ref('0.0')
let timer = null

function startTimer() {
  // 起点属于消息，不属于组件；切走后重挂载仍从原请求时间继续计时。
  const startedAt = props.message.startedAt ?? Date.now()
  const update = () => { seconds.value = (Math.max(0, Date.now() - startedAt) / 1000).toFixed(1) }
  update()
  clearInterval(timer)
  if (typeof window !== 'undefined') timer = setInterval(update, 100)
}

function stopTimer() {
  clearInterval(timer)
  timer = null
}

watch(
  () => [props.message.renderKey, props.message.loading, props.message.startedAt],
  ([, loading]) => (loading ? startTimer() : stopTimer()),
  { immediate: true },
)

onBeforeUnmount(stopTimer)

/** 一键复制功能 */
const copied = ref(false)
let copyTimer = null

async function onCopy() {
  const text = readableContent(props.message.content || '')
  if (!text) return
  try {
    if (navigator.clipboard?.writeText) {
      await navigator.clipboard.writeText(text)
    } else {
      const area = document.createElement('textarea')
      area.value = text
      area.style.position = 'fixed'
      area.style.opacity = '0'
      document.body.appendChild(area)
      area.select()
      document.execCommand('copy')
      area.remove()
    }
    copied.value = true
    clearTimeout(copyTimer)
    copyTimer = setTimeout(() => {
      copied.value = false
    }, 2000)
  } catch {
    /* ignore */
  }
}

onBeforeUnmount(() => clearTimeout(copyTimer))

function onExportMd() {
  const text = readableContent(props.message.content || '')
  if (!text) return
  const titleHint = (props.message.question || 'RayAgent回答')
    .slice(0, 24)
    .replace(/[\\/:*?"<>|\s]+/g, '_')
  const blob = new Blob([text], { type: 'text/markdown;charset=utf-8' })
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  link.download = `${titleHint || 'RayAgent回答'}.md`
  document.body.appendChild(link)
  link.click()
  link.remove()
  URL.revokeObjectURL(url)
  toast.success('已导出为 Markdown 文件')
}
</script>

<template>
  <!-- 系统提示：居中一行，不占对话气泡位 -->
  <p v-if="isSystem" class="system-tip">{{ message.content }}</p>

  <!-- 用户消息：靠右、圆润胶囊 -->
  <article v-else-if="isUser" class="message user">
    <div class="user-bubble" :class="{ steered: message.steered }">
      <span v-if="message.steered" class="steer-tag">实时引导</span>
      <AttachmentList :files="message.attachments || []" />
      <p class="plain">{{ message.content }}</p>
    </div>
    <UserAvatar :size="28" aria-hidden="true" />
  </article>

  <!-- AI 助手消息：Gemini 风格通透排版，无外框，阅读体验极佳 -->
  <article v-else class="message assistant" :class="{ 'is-live': message.streaming || message.loading }">
    <div class="assistant-layout">
      <div class="assistant-lead">
        <img class="assistant-avatar" :src="assistant.avatarSrc" alt="" aria-hidden="true" @error="assistant.useDefaultAvatar()" />
        <span class="assistant-name">{{ assistant.name }}</span>
      </div>

      <div class="assistant-content" :class="{ 'has-error': Boolean(message.error) }">
        <p v-if="message.toolHint && message.streaming && !showThinking" class="tool-hint" role="status">
          <span class="dots" aria-hidden="true"><span></span><span></span></span>
          {{ message.toolHint }}
        </p>

        <div v-if="showThinking" class="thinking" role="status">
          <span class="dots" aria-hidden="true"><span></span><span></span></span>
          <span>{{ message.toolHint || '正在准备回答…' }} {{ seconds }}s</span>
        </div>

        <div class="md-wrap">
          <ContentBlocks v-if="message.content" :content="message.content" :streaming="Boolean(message.streaming)" :submit-quiz="submitQuiz" />
          <span v-if="message.streaming" class="streaming-cursor" aria-hidden="true"></span>
        </div>

        <p v-if="showCitations" class="sr-only">本条回答引用了 {{ message.citations.length }} 个知识库片段</p>
        <CitationList
          v-if="showCitations"
          :citations="message.citations"
          :miss="Boolean(message.miss)"
          :transferring="transferring"
          @open="emit('open-citation', $event)"
          @retry-full="emit('retry-full')"
          @transfer-agent="emit('transfer-agent')"
        />

        <p v-if="message.canceled" class="state canceled">已停止生成，已保留已生成的部分</p>
        <p v-if="message.error" class="state error" role="alert">
          <RayIcon name="alert" :size="14" /> {{ message.error }}
        </p>

        <ExecutionTracePanel
          :trace="message.trace"
          :timings="message.timings"
          :streaming="Boolean(message.streaming)"
        />

        <!-- 动作操作栏：复制 / 写回知识库 / 失败重试 -->
        <div v-if="!message.streaming && (message.content || message.error)" class="assistant-actions">
          <button
            v-if="message.content"
            type="button"
            class="action-btn"
            :aria-label="copied ? '已复制内容' : '复制回答'"
            @click="onCopy"
          >
            <RayIcon :name="copied ? 'check' : 'file-text'" :size="13" />
            <span>{{ copied ? '已复制' : '复制' }}</span>
          </button>

          <button
            v-if="message.content"
            type="button"
            class="action-btn"
            aria-label="导出回答为 Markdown"
            @click="onExportMd"
          >
            <RayIcon name="download" :size="13" />
            <span>导出 .md</span>
          </button>

          <button
            v-if="canWriteBack"
            type="button"
            class="action-btn"
            :disabled="writing || message.written"
            :aria-label="message.written ? '已写入知识库' : '把这条回答写入知识库'"
            @click="emit('write-kb', message)"
          >
            <RayIcon name="download" :size="13" />
            <span>{{ message.written ? '已写入知识库' : writing ? '写入中…' : '写入知识库' }}</span>
          </button>

          <button
            v-if="message.error"
            type="button"
            class="action-btn retry"
            :disabled="retrying"
            @click="emit('retry', message)"
          >
            <RayIcon name="refresh" :size="13" />
            <span>{{ retrying ? '重试中…' : '重试' }}</span>
          </button>
        </div>
      </div>
    </div>
  </article>
</template>

<style scoped>
.message {
  display: flex;
  width: 100%;
  min-width: 0;
}

.message.is-live {
  animation: ray-fade-up var(--fast) both;
}

/* ── 用户气泡：Gemini 风格圆润灰蓝胶囊 ── */
.message.user {
  justify-content: flex-end;
  align-items:flex-start;
  gap:8px;
}

.user-bubble {
  max-width: min(680px, 85%, calc(100% - 44px));
  padding: 12px 18px;
  border-radius: 20px 20px 4px 20px;
  background: var(--user-bubble);
  border: 1px solid var(--border);
  box-shadow: var(--shadow-lv1);
  color: var(--text);
  font-size: 14.5px;
  line-height: 1.65;
}

.user-bubble.steered {
  border-color: color-mix(in srgb, var(--accent) 42%, var(--border));
}

.steer-tag {
  display: inline-block;
  margin-bottom: 4px;
  padding: 1px 7px;
  border-radius: var(--radius-pill);
  font-size: 11px;
  font-weight: 600;
  color: var(--accent);
  background: color-mix(in srgb, var(--accent) 12%, transparent);
}

.plain {
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}

/* ── AI 助手气泡：Gemini 风格通透文档排版 ── */
.message.assistant {
  justify-content: flex-start;
}

.assistant-layout {
  display: flex;
  flex-direction: column;
  gap: 8px;
  width: 100%;
  max-width: 100%;
  min-width: 0;
}

.assistant-lead {
  display: flex;
  align-items: center;
  gap: 8px;
}

.assistant-avatar {
  display: block;
  width: 24px;
  height: 24px;
  border-radius: 50%;
  object-fit: cover;
  box-shadow: 0 1px 6px rgba(66, 133, 244, 0.25);
  flex: none;
}

.assistant-name {
  font-size: 13px;
  font-weight: 600;
  color: var(--text);
  letter-spacing: 0.01em;
}

.assistant-content {
  min-width: 0;
  padding-left: 32px;
  font-size: 14.5px;
  line-height: 1.72;
  color: var(--text);
}

.md-wrap {
  position: relative;
  display: inline-block;
  width: 100%;
  min-width: 0;
}

/* 流式打字动态微光标 */
.streaming-cursor {
  display: inline-block;
  width: 7px;
  height: 15px;
  margin-left: 4px;
  vertical-align: -2px;
  border-radius: 2px;
  background: var(--accent);
  animation: cursor-pulse 0.8s infinite ease-in-out;
}

@keyframes cursor-pulse {
  0%, 100% { opacity: 0.2; transform: scaleY(0.9); }
  50% { opacity: 1; transform: scaleY(1); }
}

.thinking,
.tool-hint {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 12.5px;
  color: var(--text-dim);
  margin-bottom: 6px;
}

.dots {
  display: inline-flex;
  gap: 3px;
}

.dots span {
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: var(--accent);
  animation: bubble-bounce 1s infinite ease-in-out;
}

.dots span:nth-child(2) {
  animation-delay: 0.15s;
}

.dots span:nth-child(3) {
  animation-delay: 0.3s;
}

@keyframes bubble-bounce {
  0%, 60%, 100% { transform: translateY(0); opacity: 0.45; }
  30% { transform: translateY(-4px); opacity: 1; }
}

.state {
  margin-top: 8px;
  font-size: 12px;
}

.state.canceled {
  color: var(--warn);
}

.state.error {
  display: flex;
  align-items: center;
  gap: 6px;
  color: var(--danger);
  margin-top: 8px;
}

/* ── 动作工具栏 ── */
.assistant-actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  margin-top: 12px;
  opacity: 0.75;
  transition: opacity var(--fast);
}

.message.assistant:hover .assistant-actions {
  opacity: 1;
}

@media (hover: none) {
  .assistant-actions {
    opacity: 1;
  }
}

.action-btn {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  height: 28px;
  padding: 0 10px;
  border-radius: var(--radius-pill);
  border: 1px solid var(--border);
  background: var(--bg-2);
  color: var(--text-muted);
  font-size: 12px;
  transition: color var(--fast), border-color var(--fast), background var(--fast);
}

.action-btn:hover:not(:disabled) {
  color: var(--accent);
  border-color: color-mix(in srgb, var(--accent) 30%, var(--border));
  background: var(--bg-3);
}

.action-btn.retry {
  color: var(--danger);
  border-color: color-mix(in srgb, var(--danger) 30%, transparent);
}

.action-btn.retry:hover:not(:disabled) {
  background: color-mix(in srgb, var(--danger) 10%, transparent);
}

.action-btn:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.system-tip {
  text-align: center;
  font-size: 12px;
  color: var(--text-dim);
  padding: 4px 0;
  width: 100%;
}

@media (max-width: 640px) {
  .user-bubble {
    max-width: 92%;
    padding: 10px 14px;
  }
  .assistant-content {
    padding-left: 0;
  }
  /* 动作按钮抬到 32px：28px 在手指下经常点空 */
  .action-btn {
    height: 32px;
    padding: 0 12px;
  }
  .assistant-actions {
    gap: 8px;
  }
}
</style>
