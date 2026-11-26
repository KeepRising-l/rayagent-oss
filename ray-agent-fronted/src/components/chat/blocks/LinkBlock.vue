<script setup>
import { ref, computed } from 'vue'
const props = defineProps({ block: { type: Object, required: true } })
const failed = ref(false)
const hostname = computed(() => new URL(props.block.url).hostname)
</script>
<template>
  <a class="rich-card link-card" :href="block.url" target="_blank" rel="noopener noreferrer" referrerpolicy="no-referrer">
    <img v-if="block.thumbnail && !failed" :src="block.thumbnail" alt="" loading="lazy" referrerpolicy="no-referrer" @error="failed = true" />
    <div>
      <h3>{{ block.title }} ↗</h3>
      <p>{{ block.description }}</p>
      <span class="rich-note">{{ hostname }}</span>
    </div>
  </a>
</template>
<style scoped>.link-card { display: flex; gap: 14px; text-decoration: none; color: inherit; align-items: center; } img { width: 72px; height: 72px; border-radius: 10px; object-fit: cover; flex: none; } .link-card div { min-width: 0; } p { font-size: 14px; line-height: 1.6; } a:hover { border-color: var(--text-muted, #777); }</style>
