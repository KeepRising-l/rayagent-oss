<script setup>
import { computed, reactive, ref } from 'vue'
import AnswerPreview from '../AnswerPreview.vue'
const props = defineProps({ block: { type: Object, required: true } })
const images = computed(() => (props.block.type === 'image' ? [props.block] : props.block.images).map(i => ({ src: i.url, alt: i.alt })))
const failed = reactive({}), loaded = reactive({}), preview = ref(null)
</script>
<template>
  <section class="rich-card">
    <div class="gallery">
      <figure v-for="(image, i) in images" :key="image.src">
        <button type="button" :aria-label="`放大图片：${image.alt}`" :disabled="failed[i]" @click="preview = { kind: 'image', images, index: i }">
          <span v-if="failed[i]" role="status">图片加载失败</span>
          <template v-else>
            <span v-if="!loaded[i]" class="rich-note" role="status">图片加载中…</span>
            <img :src="image.src" :alt="image.alt" loading="lazy" referrerpolicy="no-referrer" @load="loaded[i] = true" @error="failed[i] = true" />
          </template>
        </button>
        <figcaption>{{ image.alt }}</figcaption>
      </figure>
    </div>
    <AnswerPreview v-if="preview" :preview="preview" @close="preview = null" />
  </section>
</template>
<style scoped>.gallery { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(180px, 100%), 1fr)); gap: 12px; } figure { margin: 0; min-width: 0; } button { width: 100%; padding: 0; overflow: hidden; } img { width: 100%; max-height: 360px; object-fit: contain; display: block; background: var(--bg-2, #fafafa); } figcaption { font-size: 12px; color: var(--text-muted, #666); padding: 7px 0 0; }</style>
