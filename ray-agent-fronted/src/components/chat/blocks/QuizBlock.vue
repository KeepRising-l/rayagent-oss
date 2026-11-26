<script setup>
import { ref, useId, watch } from 'vue'
const props = defineProps({ block: { type: Object, required: true }, streaming: Boolean, submit: Function })
const selected = ref(props.block.selectedOptionId || '')
const busy = ref(false), error = ref('')
const name = useId()
watch(() => props.block.selectedOptionId, value => { selected.value = value || '' })
async function send() {
  if (!selected.value || busy.value || props.block.submitted) return
  error.value = ''; busy.value = true
  try { if (!props.submit) throw new Error('请在已保存的会话中提交'); await props.submit(props.block.id, selected.value) }
  catch (e) { error.value = e.message || '提交失败，请重试' }
  finally { busy.value = false }
}
</script>
<template>
  <form class="rich-card" @submit.prevent="send">
    <fieldset :disabled="streaming || busy || block.submitted">
      <legend>{{ block.question }}</legend>
      <label v-for="option in block.options" :key="option.id">
        <input v-model="selected" type="radio" :name="name" :value="option.id" />
        <span>{{ option.label }}</span>
      </label>
      <button type="submit" :disabled="!selected || !submit">{{ busy ? '提交中…' : block.submitted ? '已提交 · 讲解见后续回答' : '提交答案 →' }}</button>
    </fieldset>
    <p v-if="error" role="alert" class="rich-error">{{ error }}</p>
    <p v-if="block.submitted" role="status" class="rich-note">已选择 {{ block.options.find(o => o.id === block.selectedOptionId)?.label }}</p>
  </form>
</template>
<style scoped>fieldset { border: 0; padding: 0; margin: 0; min-width: 0; } legend { font-weight: 650; margin-bottom: 14px; } label { display: flex; align-items: flex-start; gap: 10px; padding: 10px 0; cursor: pointer; line-height: 1.6; } input { width: 19px; height: 19px; flex: none; margin-top: 3px; accent-color: #171717; } button { width: 100%; margin-top: 12px; } fieldset:disabled label { cursor: default; }</style>
