<script setup>
import { computed, onMounted, ref, watch } from 'vue'
import RayIcon from '@/components/ui/RayIcon.vue'

const props = defineProps({ preview: { type: Object, required: true } })
const emit = defineEmits(['close'])
const dialog = ref(null)
const index = ref(props.preview.index || 0)
const zoomed = ref(false)
const imageFailed = ref(false)
const image = computed(() => props.preview.images?.[index.value])
let pointerX = null

function move(offset) {
  const count = props.preview.images?.length || 0
  if (count < 2) return
  index.value = (index.value + offset + count) % count
}
watch(index, () => { zoomed.value = false; imageFailed.value = false })

function onKeydown(event) {
  if (event.key === 'ArrowLeft' || event.key === 'ArrowRight') {
    event.preventDefault()
    move(event.key === 'ArrowLeft' ? -1 : 1)
  }
}
function onPointerUp(event) {
  if (pointerX != null && !zoomed.value && Math.abs(event.clientX - pointerX) > 60) {
    move(event.clientX < pointerX ? 1 : -1)
  }
  pointerX = null
}
onMounted(() => dialog.value?.showModal())
</script>

<template>
  <dialog ref="dialog" class="answer-preview image-dialog" aria-labelledby="answer-preview-title"
    @close="emit('close')" @keydown="onKeydown" @click="event => { if (event.target === dialog) dialog.close() }">
    <section class="preview-shell">
      <header class="preview-head">
        <div class="preview-title">
          <RayIcon name="search" :size="17" />
          <h2 id="answer-preview-title">图片查看</h2>
          <span class="muted">{{ index + 1 }} / {{ preview.images.length }}</span>
        </div>
        <button class="preview-icon" type="button" aria-label="关闭预览" autofocus @click="dialog.close()"><RayIcon name="close" /></button>
      </header>
        <div class="image-stage" :class="{ zoomed }" @pointerdown="pointerX = $event.clientX" @pointerup="onPointerUp" @pointercancel="pointerX = null">
          <p v-if="imageFailed" class="muted" role="status">图片加载失败，请稍后重新打开。</p>
          <img v-else :key="image.src" :src="image.src" :alt="image.alt" referrerpolicy="no-referrer" draggable="false" @error="imageFailed = true" />
        </div>
        <footer class="image-toolbar">
          <button class="preview-control" type="button" :disabled="preview.images.length < 2" aria-label="上一张图片" @click="move(-1)"><RayIcon name="chevron-left" />上一张</button>
          <button class="preview-control" type="button" :disabled="imageFailed" @click="zoomed = !zoomed">{{ zoomed ? '适应窗口' : '查看原尺寸' }}</button>
          <button class="preview-control" type="button" :disabled="preview.images.length < 2" aria-label="下一张图片" @click="move(1)">下一张<RayIcon name="chevron-right" /></button>
        </footer>
        <p class="preview-caption">{{ image.alt }}</p>
    </section>
  </dialog>
</template>

<style scoped>
.answer-preview { width: min(1120px, 94vw); height: min(820px, 90dvh); max-width: 100vw; max-height: 96dvh; margin: auto; padding: 0; border: 1px solid var(--border); border-radius: 20px; background: var(--panel-bg); color: var(--text); box-shadow: 0 24px 100px #0005; overflow: hidden; }
.answer-preview::backdrop { background: #10182899; backdrop-filter: blur(6px); }
.preview-shell { height: 100%; display: flex; flex-direction: column; min-width: 0; }
.preview-head, .preview-title, .image-toolbar { display: flex; align-items: center; gap: 8px; }
.preview-head { justify-content: space-between; padding: 14px 18px; border-bottom: 1px solid var(--border); flex: none; }
.preview-title h2 { font-size: 15px; font-weight: 650; margin: 0; }
.muted { font-size: 12px; color: var(--text-muted); }
.preview-icon, .preview-control { display: inline-flex; align-items: center; justify-content: center; gap: 5px; min-height: 36px; padding: 6px 10px; border-radius: 9px; background: transparent; color: var(--text-muted); border: 1px solid transparent; font-size: 12px; cursor: pointer; }
.preview-icon { width: 36px; padding: 6px; }
.preview-icon:hover, .preview-control:hover { background: var(--hover); color: var(--text); }
button:disabled { opacity: .4; cursor: default; }
.image-stage { flex: 1; min-height: 0; overflow: auto; display: grid; place-items: center; padding: 16px; background: var(--bg-2); overscroll-behavior: contain; touch-action: pan-y; }
.image-stage img { max-width: 100%; max-height: 100%; object-fit: contain; border-radius: 8px; }
.image-stage.zoomed { display: block; touch-action: auto; }
.image-stage.zoomed img { max-width: none; max-height: none; }
.image-toolbar { justify-content: center; flex: none; padding: 10px 8px 0; }
.preview-caption { flex: none; font-size: 12px; line-height: 1.5; color: var(--text-muted); margin: 0; padding: 10px 16px 14px; text-align: center; overflow-wrap: anywhere; }
@media (max-width: 640px) {
  .answer-preview { width: 100vw; height: 94dvh; border-radius: 18px 18px 0 0; margin: auto 0 0; }
  .preview-head { padding: 10px 12px; }
  .preview-caption { font-size: 11px; padding: 8px 12px; }
}
</style>
