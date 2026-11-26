<script setup>
import { onBeforeUnmount, reactive, ref, watch } from 'vue'
import RayIcon from '@/components/ui/RayIcon.vue'
import AnswerPreview from '@/components/chat/AnswerPreview.vue'
import { attachmentApi } from '@/api/attachments'
import { toast } from '@/composables/useToast'

const props = defineProps({ files: { type: Array, default: () => [] }, removable: Boolean })
const emit = defineEmits(['remove'])
const images = reactive({})
const failed = reactive({})
const preview = ref(null)
let disposed = false
const loading = new Set()

watch(() => props.files.map(file => `${file.id}:${file.status || ''}`).join(','), async () => {
  const ids = new Set(props.files.map(file => file.id))
  for (const id of Object.keys(images)) if (!ids.has(id)) { URL.revokeObjectURL(images[id]); delete images[id] }
  for (const file of props.files) {
    if (!file.mediaType?.startsWith('image/') || file.status === 'uploading' || file.status === 'error' || images[file.id] || loading.has(file.id) || failed[file.id]) continue
    loading.add(file.id)
    try {
      const blob = await attachmentApi.content(file.id)
      if (!disposed && props.files.some(item => item.id === file.id)) images[file.id] = URL.createObjectURL(blob)
    } catch { if (!disposed) failed[file.id] = true }
    finally { loading.delete(file.id) }
  }
}, { immediate: true })

async function open(file) {
  if (file.status === 'uploading' || file.status === 'error') return
  if (images[file.id] && !failed[file.id]) {
    preview.value = { kind: 'image', images: [{ src: images[file.id], alt: file.name }], index: 0 }
    return
  }
  try {
    const url = URL.createObjectURL(await attachmentApi.content(file.id))
    const link = document.createElement('a')
    link.href = url; link.download = file.name
    document.body.appendChild(link); link.click(); link.remove()
    setTimeout(() => URL.revokeObjectURL(url), 1000)
  } catch (error) { toast.error(error.message || '无法读取附件') }
}

onBeforeUnmount(() => { disposed = true; Object.values(images).forEach(url => URL.revokeObjectURL(url)) })
</script>

<template>
  <div v-if="files.length" class="attachment-list" aria-label="消息附件">
    <div v-for="file in files" :key="file.id" class="attachment" :class="{ failed: file.status === 'error' }">
      <button class="file-body" type="button" :disabled="file.status === 'uploading' || file.status === 'error'" :aria-label="`查看附件：${file.name}`" @click="open(file)">
        <img v-if="images[file.id] && !failed[file.id]" class="thumbnail" :src="images[file.id]" :alt="file.name" @error="failed[file.id] = true" />
        <RayIcon v-else :name="file.mediaType?.startsWith('image/') ? 'image' : 'file-text'" :size="24" />
        <span class="file-info">
          <strong>{{ file.name }}</strong>
          <span v-if="file.status === 'uploading'" role="status">上传解析中…</span>
          <span v-else-if="file.status === 'error'" role="alert">{{ file.error }}</span>
          <span v-else-if="failed[file.id]">图片预览失败，可点击下载</span>
          <span v-else>{{ Math.max(1, Math.ceil(file.size / 1024)) }} KB</span>
        </span>
      </button>
      <button v-if="removable" class="remove-file" type="button" :aria-label="`移除附件：${file.name}`" @click="emit('remove', file.id)"><RayIcon name="close" :size="14" /></button>
    </div>
    <AnswerPreview v-if="preview" :preview="preview" @close="preview = null" />
  </div>
</template>

<style scoped>
.attachment-list { display: flex; flex-wrap: wrap; gap: 8px; min-width: 0; }
.attachment { display: flex; align-items: center; gap: 4px; min-width: 0; max-width: 100%; border: 1px solid var(--border); border-radius: var(--radius-md); background: var(--panel-bg); }
.attachment.failed { border-color: var(--danger); }
.file-body { display: flex; align-items: center; gap: 9px; min-width: 0; padding: 8px 10px; text-align: left; color: var(--text-muted); }
.file-body:disabled { cursor: default; }
.file-info { display: grid; gap: 3px; min-width: 0; }
.file-info strong { max-width: 200px; font-size: 12px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; color: var(--text); }
.file-info span { font-size: 10px; color: var(--text-dim); }
.thumbnail { width: 40px; height: 40px; object-fit: cover; border-radius: 5px; }
.remove-file { display: grid; place-items: center; flex: none; width: 28px; height: 28px; margin-right: 3px; border-radius: 50%; color: var(--text-dim); }
.remove-file:hover { background: var(--hover); }
</style>
