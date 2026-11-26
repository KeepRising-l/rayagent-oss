<script setup>
import { onMounted, ref } from 'vue'

import { authApi } from '@/api/auth'
import RayInput from '@/components/ui/RayInput.vue'

/**
 * 图形验证码字段
 *
 * 连续登录失败 3 次后由后端要求，组件自行拉取图片；点击图片可换一张。
 * 使用 v-model 绑输入值，v-model:captcha-id 绑验证码 ID。
 */
defineProps({
  modelValue: { type: String, default: '' },
  captchaId: { type: String, default: '' },
  error: { type: String, default: '' },
})

const emit = defineEmits(['update:modelValue', 'update:captchaId', 'enter'])

const image = ref('')
const loading = ref(false)

async function refresh() {
  loading.value = true
  try {
    const data = await authApi.captcha()
    image.value = data.image
    emit('update:captchaId', data.captchaId)
    emit('update:modelValue', '')
  } catch {
    image.value = ''
  } finally {
    loading.value = false
  }
}

onMounted(refresh)
defineExpose({ refresh })
</script>

<template>
  <div class="captcha-field">
    <RayInput
      :model-value="modelValue"
      label="图形验证码"
      placeholder="输入图中 4 位字符"
      autocomplete="off"
      maxlength="4"
      :error="error"
      @update:model-value="emit('update:modelValue', $event)"
      @enter="emit('enter')"
    >
      <template #suffix>
        <button
          class="captcha-image"
          type="button"
          :disabled="loading"
          title="点击换一张"
          aria-label="刷新图形验证码"
          @click="refresh"
        >
          <img v-if="image" :src="image" alt="图形验证码" />
          <span v-else class="captcha-placeholder">{{ loading ? '加载中…' : '点击刷新' }}</span>
        </button>
      </template>
    </RayInput>
    <p class="captcha-hint">看不清？点击图片换一张</p>
  </div>
</template>

<style scoped>
.captcha-field {
  display: grid;
  gap: 4px;
}

.captcha-image {
  flex: none;
  width: 96px;
  height: 32px;
  border-radius: var(--radius-sm);
  overflow: hidden;
  border: 1px solid var(--border);
  display: grid;
  place-items: center;
  background: var(--bg-3);
}

.captcha-image img {
  width: 100%;
  height: 100%;
  object-fit: cover;
}

.captcha-placeholder {
  font-size: 10px;
  color: var(--text-dim);
}

.captcha-hint {
  font-size: 11px;
  color: var(--text-dim);
}
</style>
