<script setup>
defineProps({ sources: { type: Array, default: () => [] } })
</script>

<template>
  <details v-if="sources.length" class="search-sources">
    <summary>参考来源（{{ sources.length }}）</summary>
    <ul>
      <li v-for="source in sources" :key="source.id">
        <a :href="source.url" target="_blank" rel="noopener noreferrer" referrerpolicy="no-referrer">
          {{ source.title }} <span aria-hidden="true">↗</span>
        </a>
        <span class="source-domain">{{ source.hostname }}</span>
      </li>
    </ul>
  </details>
</template>

<style scoped>
.search-sources { font-size: 13px; line-height: 1.6; color: var(--text-muted); min-width: 0; }
summary { cursor: pointer; width: fit-content; padding: 4px 0; }
summary:hover, a:hover { color: var(--text); }
summary:focus-visible, a:focus-visible { outline: 2px solid var(--text); outline-offset: 3px; }
ul { list-style: none; padding: 4px 0 0; margin: 0; display: grid; gap: 8px; }
li { display: grid; gap: 1px; }
a { color: var(--text); text-decoration: none; overflow-wrap: anywhere; }
.source-domain { font-size: 12px; }
</style>
