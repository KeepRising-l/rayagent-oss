<script setup>
import { ref, useId, onMounted, onBeforeUnmount } from 'vue'
import { buildPreviewDocument } from '@/utils/htmlPreview'
const props = defineProps({ block: { type: Object, required: true }, streaming: Boolean })
const source = ref(false), key = ref(0), sourceId = useId()
const frame = ref(null), error = ref(''), loading = ref(true)
function diagnostic(event) {
  if (event.source === frame.value?.contentWindow && event.data?.type === 'ray-preview-error') error.value = String(event.data.message || '脚本运行失败').slice(0, 200)
}
function reload() { error.value = ''; loading.value = true; key.value++ }
onMounted(() => window.addEventListener('message', diagnostic))
onBeforeUnmount(() => window.removeEventListener('message', diagnostic))
</script>
<template>
  <section class="rich-card html-block">
    <header>
      <h3>{{ block.title || 'HTML' }}</h3>
      <div>
        <button type="button" aria-label="重新运行 HTML" @click="reload">↻</button>
        <button type="button" :aria-pressed="source" :aria-controls="sourceId" @click="source = !source">{{ source ? '预览' : '&lt;/&gt; 代码' }}</button>
      </div>
    </header>
    <p v-if="streaming" role="status" class="rich-note">正在生成网页，完成后自动展示…</p>
    <p v-else-if="loading" role="status" class="rich-note">预览加载中…</p>
    <iframe v-if="!streaming" v-show="!source" :key="key" ref="frame" :title="block.title || 'HTML 沙箱预览'" sandbox="allow-scripts" referrerpolicy="no-referrer" :srcdoc="buildPreviewDocument(props.block.html)" @load="loading = false" />
    <pre v-show="source" :id="sourceId">
      <code>{{ block.html }}</code>
    </pre>
    <p v-if="error" role="alert" class="rich-error">预览脚本错误：{{ error }}</p>
    <p class="rich-note">隔离预览 · 外部网络资源受限</p>
  </section>
</template>
<style scoped>.html-block { padding: 0; overflow: hidden; } header { display: flex; justify-content: space-between; align-items: center; padding: 10px 14px; border-bottom: 1px solid var(--border, #ddd); gap: 8px; } header h3 { margin: 0; } header div { display: flex; gap: 6px; } iframe { display: block; border: 0; width: 100%; height: clamp(300px, 60vh, 640px); background: #fff; } pre { margin: 0; padding: 16px; max-height: 640px; overflow: auto; white-space: pre; } .rich-note { padding: 10px 14px; margin: 0; }</style>
