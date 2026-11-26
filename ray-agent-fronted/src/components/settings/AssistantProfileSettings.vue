<script setup>
import { onMounted, ref, watch } from 'vue'
import { useAssistantStore } from '@/stores/assistant'
import { toast } from '@/composables/useToast'
import RayButton from '@/components/ui/RayButton.vue'

const assistant = useAssistantStore()
const name = ref(assistant.name)
const input = ref(null)
watch(() => assistant.name, value => { name.value = value })
onMounted(() => assistant.load())

async function saveName() {
  const value = name.value.trim()
  if (!value || Array.from(value).length > 30 || /[\x00-\x1f\x7f<>]/.test(value)) {
    toast.warning('AI名字需为1至30个字符，不能包含换行或尖括号')
    return
  }
  try { await assistant.rename(value); toast.success('AI名字已保存') }
  catch (error) { toast.error(error.message || '保存失败') }
}
async function upload(event) {
  const file = event.target.files?.[0]
  event.target.value = ''
  if (!file) return
  if (!/\.(png|jpe?g|gif)$/i.test(file.name) || !file.size || file.size > 5 * 1024 * 1024) {
    toast.warning('请选择不超过5MB的PNG、JPEG或GIF图片')
    return
  }
  try { await assistant.upload(file); toast.success('AI头像已更新') }
  catch (error) { toast.error(error.message || '头像上传失败') }
}
async function resetAvatar() {
  try { await assistant.resetAvatar(); toast.success('已恢复默认AI头像') }
  catch (error) { toast.error(error.message || '恢复失败') }
}
</script>

<template>
  <section class="assistant-settings" aria-label="AI名字和头像">
    <div class="intro">
      <h2>AI名字和头像</h2>
      <p>用于你的所有聊天，按账号保存。</p>
    </div>
    <div v-if="assistant.error" class="error" role="alert">
      {{ assistant.error }} <button type="button" @click="assistant.load({ force: true })">重新加载</button>
    </div>
    <div class="preview" aria-label="AI显示效果预览">
      <img :src="assistant.avatarSrc" alt="AI头像预览" @error="assistant.useDefaultAvatar()" />
      <strong>{{ assistant.name }}</strong>
    </div>
    <form class="name-form" @submit.prevent="saveName">
      <label for="assistant-name">AI名字</label>
      <div class="name-controls">
        <input id="assistant-name" v-model="name" placeholder="RayAgent" :disabled="assistant.loading || assistant.busy || !assistant.ready" autocomplete="off" />
        <RayButton type="submit" size="sm" :loading="assistant.busy" :disabled="assistant.loading || !assistant.ready || name.trim() === assistant.name">保存名字</RayButton>
      </div>
      <small>最多30个字符。AI自我介绍时也会使用这个名字。</small>
    </form>
    <div class="avatar-row">
      <span>AI头像</span>
      <div class="avatar-controls">
        <RayButton size="sm" :disabled="assistant.loading || assistant.busy || !assistant.ready" @click="input?.click()">上传头像</RayButton>
        <RayButton size="sm" variant="ghost" :disabled="assistant.loading || assistant.busy || !assistant.avatarId" @click="resetAvatar">恢复默认头像</RayButton>
        <input ref="input" class="file-input" type="file" accept=".png,.jpg,.jpeg,.gif" aria-label="选择AI头像图片" @change="upload" />
      </div>
    </div>
    <small>支持PNG、JPEG和GIF，单张不超过5MB。居中裁为方形，GIF使用第一帧。</small>
    <p v-if="assistant.avatarError" class="error" role="alert">{{ assistant.avatarError }}</p>
  </section>
</template>

<style scoped>
.assistant-settings { padding: 22px 24px; margin-bottom: 18px; background: var(--panel-bg); border: 1px solid var(--border); border-radius: var(--radius-lg); }
.intro h2 { margin: 0 0 6px; font-size: 16px; font-weight: 600; color: var(--text); }
.intro p, small { color: var(--text-muted); font-size: 12px; line-height: 1.7; }
.intro p { margin: 0; }
.preview { display: flex; align-items: center; gap: 12px; padding: 22px 0; color: var(--text); }
.preview img { width: 52px; height: 52px; object-fit: cover; border-radius: 50%; border: 1px solid var(--border); }
.preview strong { overflow-wrap: anywhere; }
.name-form label, .avatar-row > span { display: block; font-size: 13px; color: var(--text); margin-bottom: 8px; }
.name-controls { display: flex; align-items: center; gap: 10px; margin-bottom: 6px; }
.name-controls input { min-width: 0; flex: 1; max-width: 340px; padding: 9px 12px; border: 1px solid var(--border); border-radius: var(--radius-sm); background: var(--input-bg); color: var(--text); font: inherit; }
.name-controls input:focus { outline: 2px solid var(--accent); outline-offset: 1px; }
.avatar-row { margin: 20px 0 6px; }
.avatar-controls { display: flex; gap: 10px; flex-wrap: wrap; }
.file-input { display: none; }
.error { color: var(--danger, #b91c1c); font-size: 12px; margin: 12px 0; }
.error button { text-decoration: underline; }
@media (max-width: 600px) { .assistant-settings { padding: 18px 16px; } }
</style>
