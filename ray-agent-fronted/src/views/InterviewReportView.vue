<script setup>
/**
 * 面试报告页（/interview/report/:id）
 *
 * 旧版报告是弹窗里的一段 innerHTML，刷新即丢、无法直链；
 * 这里独立成路由，刷新/分享链接都能直达，也让「重新生成」有稳定的落脚页。
 */
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'

import InterviewReportContent from '@/components/interview/InterviewReportContent.vue'
import { askConfirm } from '@/composables/useConfirm'
import { toast } from '@/composables/useToast'
import { useInterviewStore } from '@/stores/interview'
import { sessionApi } from '@/api/session'
import { normalizeInterviewHistory } from '@/api/interview'
import { useAuthStore } from '@/stores/auth'
import { useUiStore } from '@/stores/ui'

const route = useRoute()
const router = useRouter()
const interview = useInterviewStore()
const auth = useAuthStore()
const ui = useUiStore()

/** 重新生成/删除期间要挡住重复点击 */
const regenerating = ref(false)
const deleting = ref(false)
const conversation = ref([])
const conversationLoading = ref(false)
const conversationError = ref('')

const id = computed(() => route.params.id)

/** store 里可能已有会话里刚结束的那场面试，命中就直接用，省一次请求（也避免闪一下骨架） */
const detail = computed(() => interview.detail)
const loading = computed(() => interview.detailLoading && !detail.value)
const error = computed(() => interview.detailError)

async function load() {
  if (!id.value) return
  // 详情是按 id 缓存的：换 id 必须重新拉，同 id 刷新则走 store 里的现值
  const loaded =
    interview.detail?.id != null && String(interview.detail.id) === String(id.value)
      ? interview.detail
      : await interview.loadDetail(id.value)
  conversation.value = []
  conversationError.value = ''
  if (!loaded?.sessionId) return
  conversationLoading.value = true
  try {
    const messages = await sessionApi.messages(loaded.sessionId, auth.user?.userId)
    conversation.value = normalizeInterviewHistory(messages)
  } catch (loadError) {
    conversationError.value = loadError?.message || '面试对话加载失败'
  } finally {
    conversationLoading.value = false
  }
}

onMounted(() => {
  // 报告页是只读视图：进来就停掉可能残留的答题流，避免后台继续写会话
  interview.stopStream()
  load()
})

watch(id, () => {
  interview.detail = null
  interview.detailError = ''
  load()
})

async function onRegenerate() {
  if (!detail.value || regenerating.value || deleting.value) return
  const ok = await askConfirm({
    title: '重新生成面试报告',
    message: '将基于本次面试的历史对话重新生成报告，当前报告内容会被覆盖，是否继续？',
    confirmText: '重新生成',
    cancelText: '取消',
  })
  if (!ok) return
  regenerating.value = true
  try {
    const result = await interview.regenerateReport(detail.value)
    if (result.ok) {
      toast.success('报告已重新生成')
    } else {
      toast.error(result.error || '重新生成失败')
    }
  } finally {
    regenerating.value = false
  }
}

async function onDelete() {
  if (!detail.value?.id || deleting.value || regenerating.value) return
  const ok = await askConfirm({
    title: '删除面试记录',
    message: `确定删除「${detail.value.documentTitle || '本次模拟面试'}」的面试记录与报告吗？此操作不可撤销。`,
    confirmText: '确认删除',
    cancelText: '取消',
    danger: true,
  })
  if (!ok) return
  deleting.value = true
  try {
    const removed = await interview.removeRecord(detail.value.id)
    if (removed) {
      back()
    }
  } finally {
    deleting.value = false
  }
}

function back() {
  const sessionId = String(detail.value?.id) === String(id.value) ? detail.value?.sessionId : null
  router.replace(ui.returnTarget(route.fullPath, sessionId))
}
</script>

<template>
  <InterviewReportContent
    :interview="detail"
    :loading="loading"
    :error="error"
    :regenerating="regenerating"
    :deleting="deleting"
    :conversation="conversation"
    :conversation-loading="conversationLoading"
    :conversation-error="conversationError"
    @refresh-conversation="load"
    @back="back"
    @refresh="load"
    @regenerate="onRegenerate"
    @delete="onDelete"
  />
</template>
