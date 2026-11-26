<script setup>
import { onMounted, ref } from 'vue'
import { api, readToken } from '@/api/http'
import RayButton from '@/components/ui/RayButton.vue'

const memories = ref([])
const draft = ref('')
const editingId = ref(null)
const busy = ref(false)
const error = ref('')

async function refresh() {
  try {
    memories.value = await api.get('/memory') || []
    error.value = ''
  } catch (e) {
    error.value = e.message || '读取记忆失败'
  }
}

function edit(memory) {
  editingId.value = memory.id
  draft.value = memory.content
}

function reset() {
  editingId.value = null
  draft.value = ''
}

async function save() {
  if (!draft.value.trim() || busy.value) return
  busy.value = true
  error.value = ''
  try {
    const body = { content: draft.value.trim() }
    if (editingId.value) await api.put(`/memory/${editingId.value}`, body)
    else await api.post('/memory', body)
    reset()
    await refresh()
  } catch (e) {
    error.value = e.message || '保存失败'
  } finally {
    busy.value = false
  }
}

async function remove(memory) {
  if (busy.value) return
  busy.value = true
  try {
    await api.delete(`/memory/${memory.id}`)
    if (editingId.value === memory.id) reset()
    await refresh()
  } catch (e) {
    error.value = e.message || '删除失败'
  } finally {
    busy.value = false
  }
}

async function download() {
  try {
    const response = await fetch('/api/memory/MEMORY.md', { headers: { 'X-User-Token': readToken() } })
    if (!response.ok) throw new Error('导出失败，请检查登录状态')
    const url = URL.createObjectURL(await response.blob())
    const link = document.createElement('a')
    link.href = url
    link.download = 'MEMORY.md'
    link.click()
    URL.revokeObjectURL(url)
  } catch (e) {
    error.value = e.message || '导出失败'
  }
}

onMounted(refresh)
</script>

<template>
  <div class="memory-panel">
    <h2>长期记忆</h2>
    <p class="description">只保存你明确要求记住的信息，用于新会话。也可以在对话中说“请记住，……”；不要保存密码或密钥。</p>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <form @submit.prevent="save">
      <label for="memory-content">{{ editingId ? '编辑记忆' : '添加记忆' }}</label>
      <textarea id="memory-content" v-model="draft" maxlength="1000" rows="3"
        placeholder="例如：我偏好使用 Java 示例，解释时先讲清调用关系。" :disabled="busy"></textarea>
      <div class="actions">
        <RayButton type="submit" variant="primary" :loading="busy" :disabled="!draft.trim()">保存记忆</RayButton>
        <RayButton v-if="editingId" type="button" variant="ghost" @click="reset">取消编辑</RayButton>
        <RayButton type="button" variant="ghost" @click="download">导出 MEMORY.md</RayButton>
      </div>
    </form>
    <p v-if="!memories.length" class="description">暂无记忆。普通聊天不会自动保存到这里。</p>
    <ul>
      <li v-for="memory in memories" :key="memory.id">
        <span>{{ memory.content }}</span>
        <div class="actions">
          <RayButton type="button" variant="ghost" :disabled="busy" @click="edit(memory)">编辑</RayButton>
          <RayButton type="button" variant="danger" :disabled="busy" @click="remove(memory)">删除</RayButton>
        </div>
      </li>
    </ul>
  </div>
</template>

<style scoped>
h2 { margin: 0 0 12px; font-size: 17px; }
.description { color: var(--text-muted); font-size: 13px; line-height: 1.7; }
label { display: block; margin: 12px 0 6px; font-size: 13px; }
textarea { box-sizing: border-box; width: 100%; padding: 10px; border: 1px solid var(--border); border-radius: var(--radius-md); background: var(--input-bg); color: var(--text); resize: vertical; font: inherit; }
.actions { display: flex; gap: 8px; flex-wrap: wrap; margin-top: 8px; }
ul { list-style: none; padding: 0; margin: 18px 0 0; }
li { padding: 12px 0; border-top: 1px solid var(--border); overflow-wrap: anywhere; line-height: 1.6; }
.error { color: var(--danger, #d44); font-size: 13px; }
</style>
