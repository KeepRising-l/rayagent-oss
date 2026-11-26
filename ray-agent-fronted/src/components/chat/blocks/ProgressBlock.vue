<script setup>
defineProps({ block: { type: Object, required: true } })
</script>
<template>
  <section class="rich-card">
    <h3>{{ block.label }} · {{ block.value }}% <small>（{{ block.basis === 'estimate' ? '估计' : '测量' }}）</small>
    </h3>
    <progress :value="block.value" max="100" :aria-label="block.label" />
    <p class="rich-note">{{ block.description }}</p>
  </section>
</template>
<style scoped>progress { width: 100%; height: 16px; accent-color: #525252; margin-bottom: 8px; } small { font-weight: 400; font-size: 12px; }</style>
