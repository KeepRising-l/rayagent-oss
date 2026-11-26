<script setup>
import { computed, ref, useId } from 'vue'
import { sliderValues } from '@/utils/contentBlocks'
const props = defineProps({ block: { type: Object, required: true } })
const value = ref(props.block.value), inputId = useId()
const values = computed(() => sliderValues(props.block, Number(value.value)))
// Keep one scale across the entire range: multiplication must visibly change bar lengths.
const scale = computed(() => Math.max(1, ...[props.block.min, props.block.max].flatMap(v => sliderValues(props.block, v)).map(Math.abs)))
</script>
<template>
  <section class="rich-card">
    <h3>{{ block.label }}</h3>
    <label :for="inputId">当前参数：<output>{{ value }}</output>
    </label>
    <input :id="inputId" v-model.number="value" type="range" :min="block.min" :max="block.max" :step="block.step" />
    <p class="array" aria-live="polite">[{{ values.join(', ') }}]</p>
    <div class="bars" role="img" :aria-label="`数组条形图：${values.join(', ')}`">
      <div v-for="(v, i) in values" :key="i" class="bar-row">
        <span>{{ i + 1 }}</span>
        <div class="bar-track">
          <div :style="{ width: `${Math.abs(v) / scale * 100}%`, background: v < 0 ? '#a87878' : '#64748b' }" />
        </div>
        <output>{{ v }}</output>
      </div>
    </div>
    <p class="rich-note">{{ block.operation === 'multiply' ? '原数组 × 当前参数' : '原数组 + 当前参数' }}；可使用方向键调整。负值以不同颜色和数值标识。</p>
  </section>
</template>
<style scoped>input { display: block; width: 100%; margin: 18px 0; accent-color: #525252; } .array { font-family: monospace; overflow-wrap: anywhere; } .bars { display: grid; gap: 7px; margin: 14px 0; } .bar-row { display: grid; grid-template-columns: 22px minmax(0, 1fr) 64px; align-items: center; gap: 8px; font-size: 12px; } .bar-track { background: var(--bg-2, #eee); border-radius: 4px; } .bar-track div { min-height: 18px; border-radius: 4px; transition: width 60ms; } output { font-variant-numeric: tabular-nums; }</style>
