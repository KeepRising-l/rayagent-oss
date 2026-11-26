<script setup>
/**
 * 复选框：用于"记住我""同意条款"
 */
const props = defineProps({
  modelValue: { type: Boolean, default: false },
  disabled: Boolean,
})
const emit = defineEmits(['update:modelValue'])

function toggle() {
  if (props.disabled) return
  emit('update:modelValue', !props.modelValue)
}
</script>

<template>
  <label class="ray-check" :class="{ disabled }">
    <input
      type="checkbox"
      :checked="modelValue"
      :disabled="disabled"
      @change="emit('update:modelValue', $event.target.checked)"
    />
    <span class="box" aria-hidden="true" @click.prevent="toggle">
      <svg viewBox="0 0 24 24" width="12" height="12" fill="none" stroke="currentColor" stroke-width="3.4">
        <path d="M5 13l4 4L19 7" stroke-linecap="round" stroke-linejoin="round" />
      </svg>
    </span>
    <span class="label"><slot /></span>
  </label>
</template>

<style scoped>
.ray-check {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  cursor: pointer;
  font-size: 13px;
  color: var(--text-muted);
  user-select: none;
}

.ray-check.disabled {
  opacity: 0.55;
  cursor: not-allowed;
}

input {
  position: absolute;
  opacity: 0;
  width: 0;
  height: 0;
}

.box {
  flex: none;
  width: 17px;
  height: 17px;
  border-radius: 5px;
  border: 1px solid var(--border-strong);
  background: var(--input-bg);
  display: grid;
  place-items: center;
  color: transparent;
  transition: background var(--fast), border-color var(--fast), color var(--fast);
}

input:checked + .box {
  background: var(--accent);
  border-color: var(--accent);
  color: var(--accent-contrast);
}

input:focus-visible + .box {
  box-shadow: var(--focus-ring);
}

.label { line-height: 1.4; }
</style>
