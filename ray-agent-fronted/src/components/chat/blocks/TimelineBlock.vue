<script setup>
import { computed } from 'vue'
import { timelineTotals } from '@/utils/contentBlocks'
const props = defineProps({ block: { type: Object, required: true } })
const totals = computed(() => timelineTotals(props.block.phases))
const seconds = ms => `${Number((ms / 1000).toFixed(3))}s`
</script>
<template>
  <section class="rich-card">
    <h3>{{ block.title }} <small>（{{ block.basis === 'estimate' ? '估计' : '测量' }}）</small>
    </h3>
    <section v-for="kind in ['sequential', 'parallel']" :key="kind" class="lane">
      <h4>{{ kind === 'sequential' ? '顺序执行' : '并行执行（同时开始）' }} · 总计 {{ seconds(totals[kind]) }}</h4>
      <div :class="['stages', kind]">
        <div v-for="(phase, i) in block.phases" :key="i" class="phase" :style="{ width: `${phase.durationMs / totals.sequential * 100}%`, background: i % 2 ? '#52746f' : '#64748b' }">
          <span>{{ phase.label }} {{ seconds(phase.durationMs) }}</span>
        </div>
      </div>
    </section>
    <ul class="rich-note">
      <li v-for="(p, i) in block.phases" :key="i">{{ p.label }}：{{ seconds(p.durationMs) }}</li>
    </ul>
  </section>
</template>
<style scoped>small { font-weight: 400; font-size: 12px; } h4 { font-size: 14px; margin: 16px 0 8px; } .stages { display: flex; width: 100%; } .stages.parallel { flex-direction: column; gap: 5px; } .phase { min-height: 36px; color: white; border-radius: 5px; display: flex; align-items: center; justify-content: center; position: relative; } .phase span { padding: 5px; font-size: 12px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; } ul { margin: 14px 0 0; padding-left: 20px; }</style>
