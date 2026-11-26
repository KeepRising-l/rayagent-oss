<script setup>
import { computed, ref, useId } from 'vue'
import { diagramLayout } from '@/utils/contentBlocks'
const props = defineProps({ block: { type: Object, required: true } })
const marker = useId(), zoom = ref(1)
const layout = computed(() => diagramLayout(props.block))
const position = id => layout.value.positions[id]
function edgePath(edge) {
  const a = position(edge.from), b = position(edge.to)
  if (edge.from === edge.to) return `M ${a.x + 110} ${a.y} C ${a.x + 160} ${a.y - 50}, ${a.x + 160} ${a.y + 50}, ${a.x + 110} ${a.y + 20}`
  const middle = (a.y + b.y) / 2
  return `M ${a.x} ${a.y + 36} C ${a.x} ${middle}, ${b.x} ${middle}, ${b.x} ${b.y - 36}`
}
function labelLines(label) {
  const characters = Array.from(label)
  return characters.length <= 16 ? [label] : [characters.slice(0, 16).join(''), characters.slice(16, 32).join('') + (characters.length > 32 ? '…' : '')]
}
</script>
<template>
  <section class="rich-card">
    <header>
      <h3>{{ block.title }}</h3>
      <div>
        <button type="button" aria-label="缩小图表" :disabled="zoom <= .75" @click="zoom -= .25">−</button>
        <button type="button" aria-label="放大图表" :disabled="zoom >= 2" @click="zoom += .25">+</button>
      </div>
    </header>
    <div class="diagram-scroll" tabindex="0" :aria-label="`${block.title}，可滚动和缩放`">
      <svg :viewBox="`0 0 ${layout.width} ${layout.height}`" :style="{ width: `${zoom * 100}%`, minWidth: `${layout.width * zoom}px` }" role="img" :aria-label="block.title">
        <defs>
          <marker :id="marker" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto-start-reverse">
            <path d="M 0 0 L 10 5 L 0 10 z" fill="currentColor" />
          </marker>
        </defs>
        <g v-for="(edge, i) in block.edges" :key="i">
          <path :d="edgePath(edge)" fill="none" stroke="currentColor" stroke-width="1.5" :marker-end="`url(#${marker})`" />
          <text v-if="edge.label" :x="(position(edge.from).x + position(edge.to).x) / 2 + 6" :y="(position(edge.from).y + position(edge.to).y) / 2" font-size="11" fill="currentColor">{{ edge.label }}</text>
        </g>
        <g v-for="node in layout.nodes" :key="node.id">
          <title>{{ node.label }}</title>
          <rect :x="node.x - 110" :y="node.y - 36" width="220" height="72" rx="10" fill="var(--bg-2, #f5f5f5)" stroke="var(--border, #ccc)" />
          <text :x="node.x" :y="node.y - (labelLines(node.label).length > 1 ? 5 : -5)" text-anchor="middle" font-size="13" fill="currentColor"><tspan v-for="(line, lineIndex) in labelLines(node.label)" :key="lineIndex" :x="node.x" :dy="lineIndex ? 18 : 0">{{ line }}</tspan></text>
        </g>
      </svg>
    </div>
    <details class="rich-note">
      <summary>查看图表的文字关系</summary>
      <p>{{ block.nodes.map(n => n.label).join('、') }}</p>
      <ul>
        <li v-for="(edge, i) in block.edges" :key="i">{{ block.nodes.find(n => n.id === edge.from)?.label }} → {{ block.nodes.find(n => n.id === edge.to)?.label }} {{ edge.label }}</li>
      </ul>
    </details>
  </section>
</template>
<style scoped>header { display: flex; align-items: center; justify-content: space-between; gap: 8px; } header div { display: flex; gap: 6px; } .diagram-scroll { overflow: auto; max-height: 620px; margin: 8px 0; } svg { display: block; min-width: 360px; color: var(--text-muted, #555); } details { margin-top: 10px; } summary { cursor: pointer; }</style>
