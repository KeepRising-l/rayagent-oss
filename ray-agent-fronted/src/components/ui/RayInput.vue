<script setup>
import { computed, ref, useId } from 'vue'

/**
 * 表单输入框
 *
 * 相对旧版的关键改进：字段级错误提示（红框 + 文案，配合 aria-invalid）、
 * 密码可见性切换、前缀/后缀插槽、从 label 到 input 的正确关联。
 */
const props = defineProps({
  modelValue: { type: String, default: '' },
  label: { type: String, default: '' },
  type: { type: String, default: 'text' },
  placeholder: { type: String, default: '' },
  autocomplete: { type: String, default: 'off' },
  error: { type: String, default: '' },
  hint: { type: String, default: '' },
  maxlength: { type: [String, Number], default: undefined },
  inputmode: { type: String, default: undefined },
  size: { type: String, default: 'md' },
  disabled: Boolean,
  required: Boolean,
  /** 无框形态：去掉边框和底色，只剩文字（聚焦时文字下才出现一条极淡短线） */
  bare: Boolean,
  /** 副操作（如"发送验证码"倒计时按钮） */
  trailing: { type: String, default: '' },
  trailingDisabled: Boolean,
  trailingLoading: Boolean,
})

const emit = defineEmits(['update:modelValue', 'enter', 'blur', 'trailing-click'])

const uid = useId()
const revealed = ref(false)

const inputType = computed(() => (props.type === 'password' && revealed.value ? 'text' : props.type))
const describedBy = computed(() => (props.error ? `${uid}-error` : props.hint ? `${uid}-hint` : undefined))

function onInput(event) {
  emit('update:modelValue', event.target.value)
}
</script>

<template>
  <div class="ray-field" :class="{ 'has-error': !!error, 'is-disabled': disabled }">
    <label v-if="label" class="ray-field-label" :for="uid">
      {{ label }}<span v-if="required" class="req" aria-hidden="true">*</span>
    </label>

    <div class="ray-field-row">
      <div class="ray-field-box" :class="[size, { bare }]">
        <span v-if="$slots.prefix" class="affix" aria-hidden="true"><slot name="prefix" /></span>

        <input
          :id="uid"
          :type="inputType"
          :value="modelValue"
          :placeholder="placeholder"
          :autocomplete="autocomplete"
          :maxlength="maxlength"
          :inputmode="inputmode"
          :disabled="disabled"
          :required="required"
          :aria-invalid="error ? 'true' : 'false'"
          :aria-describedby="describedBy"
          @input="onInput"
          @keydown.enter.prevent="emit('enter')"
          @blur="emit('blur', $event)"
        />

        <button
          v-if="type === 'password'"
          class="affix-btn"
          type="button"
          :aria-label="revealed ? '隐藏密码' : '显示密码'"
          :title="revealed ? '隐藏密码' : '显示密码'"
          @click="revealed = !revealed"
        >
          <svg v-if="revealed" width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8">
            <path d="M3 3l18 18" stroke-linecap="round" />
            <path d="M10.6 5.2A9.9 9.9 0 0 1 12 5c5 0 9 4.5 9 7 0 .9-.5 2-1.4 3.1M6.2 6.7C4.3 8.1 3 9.9 3 12c0 2.5 4 7 9 7 1.5 0 2.9-.4 4.1-1" stroke-linecap="round" />
            <path d="M9.9 9.9a3 3 0 0 0 4.2 4.2" stroke-linecap="round" />
          </svg>
          <svg v-else width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8">
            <path d="M21 12c0 2.5-4 7-9 7s-9-4.5-9-7 4-7 9-7 9 4.5 9 7Z" />
            <circle cx="12" cy="12" r="3" />
          </svg>
        </button>

        <slot name="suffix" />
      </div>

      <button
        v-if="trailing"
        class="ray-field-trailing"
        :class="{ bare }"
        type="button"
        :disabled="trailingDisabled || trailingLoading"
        @click="emit('trailing-click')"
      >
        <span v-if="trailingLoading" class="spinner" aria-hidden="true"></span>
        {{ trailing }}
      </button>
    </div>

    <p v-if="error" :id="`${uid}-error`" class="ray-field-msg error" role="alert">{{ error }}</p>
    <p v-else-if="hint" :id="`${uid}-hint`" class="ray-field-msg hint">{{ hint }}</p>
  </div>
</template>

<style scoped>
.ray-field {
  display: grid;
  gap: 6px;
  min-width: 0;
}

.ray-field-label {
  font-size: 12px;
  color: var(--text-muted);
  font-weight: 500;
}

.req {
  color: var(--danger);
  margin-left: 3px;
}

.ray-field-row {
  display: flex;
  gap: 8px;
  align-items: stretch;
  min-width: 0;
}

.ray-field-box {
  flex: 1;
  min-width: 0;
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 0 12px;
  border: 1px solid var(--border-2);
  border-radius: var(--radius-md);
  background: var(--input-bg);
  transition: border-color var(--fast), box-shadow var(--fast), background var(--fast);
}

.ray-field-box.sm { height: 34px; }
.ray-field-box.md { height: 42px; }
.ray-field-box.lg { height: 48px; }

.ray-field-box:focus-within {
  border-color: var(--accent);
  box-shadow: var(--focus-ring);
}

.has-error .ray-field-box {
  border-color: var(--danger);
}

.has-error .ray-field-box:focus-within {
  box-shadow: 0 0 0 3px color-mix(in srgb, var(--danger) 20%, transparent);
}

/* ── 无框形态：只有文字，聚焦时文字下出现一条极淡短线 ── */
.ray-field-box.bare {
  padding: 0 2px;
  border: none;
  border-radius: 0;
  background: transparent;
  box-shadow: inset 0 -1px 0 transparent;
}

.ray-field-box.bare:focus-within {
  border-color: transparent;
  box-shadow: inset 0 -1px 0 var(--border-strong);
}

.has-error .ray-field-box.bare,
.has-error .ray-field-box.bare:focus-within {
  border-color: transparent;
  box-shadow: inset 0 -1px 0 var(--danger);
}

.ray-field-trailing.bare {
  height: 36px;
  align-self: center;
  padding: 0 8px;
  border: none;
  border-radius: var(--radius-sm);
  background: transparent;
  color: var(--accent);
  font-weight: 600;
}

.ray-field-trailing.bare:hover:not(:disabled) {
  background: var(--hover);
  color: var(--accent);
}

.is-disabled .ray-field-box {
  opacity: 0.6;
}

input {
  flex: 1;
  min-width: 0;
  height: 100%;
  border: none;
  outline: none;
  background: transparent;
  font-size: 14px;
  color: var(--text);
}

/* 聚焦状态由外层 .ray-field-box 统一呈现，避免全局 :focus-visible 在输入文字周围再画一圈。 */
input:focus,
input:focus-visible {
  outline: none;
  box-shadow: none;
}

input::placeholder {
  color: var(--text-dim);
}

.affix {
  display: inline-flex;
  color: var(--text-dim);
  font-size: 14px;
}

.affix-btn {
  display: inline-flex;
  padding: 4px;
  border-radius: var(--radius-sm);
  color: var(--text-dim);
}

.affix-btn:hover {
  color: var(--text);
  background: var(--hover);
}

.ray-field-trailing {
  flex: none;
  height: 42px;
  padding: 0 12px;
  border-radius: var(--radius-md);
  border: 1px solid var(--border-2);
  background: var(--input-bg);
  color: var(--text-muted);
  font-size: 12px;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  transition: color var(--fast), border-color var(--fast), background var(--fast);
}

.ray-field-trailing:hover:not(:disabled) {
  color: var(--accent);
  border-color: color-mix(in srgb, var(--accent) 40%, transparent);
}

.ray-field-trailing:disabled {
  opacity: 0.55;
  cursor: not-allowed;
}

.ray-field-msg {
  font-size: 12px;
  line-height: 1.5;
}

.ray-field-msg.error { color: var(--danger); }
.ray-field-msg.hint { color: var(--text-dim); }

.spinner {
  width: 12px;
  height: 12px;
  border-radius: 50%;
  border: 2px solid currentColor;
  border-top-color: transparent;
  animation: ray-spin 0.7s linear infinite;
}
</style>
