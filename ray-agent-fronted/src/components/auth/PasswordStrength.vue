<script setup>
import { computed } from 'vue'

import RayIcon from '@/components/ui/RayIcon.vue'
import { PASSWORD_MIN, passwordStrength, STRENGTH_LABELS } from '@/utils/password'

/**
 * 密码强度条 + 规则清单
 *
 * 规则与后端 PasswordPolicy 对齐（见 utils/password.js 注释）。
 */
const props = defineProps({
  password: { type: String, default: '' },
})

const score = computed(() => passwordStrength(props.password))

const rules = computed(() => [
  { ok: props.password.length >= PASSWORD_MIN, text: `至少 ${PASSWORD_MIN} 位` },
  { ok: /[A-Za-z]/.test(props.password) && /\d/.test(props.password), text: '含字母与数字' },
  { ok: props.password.length > 0 && /[^A-Za-z0-9]/.test(props.password), text: '含符号更安全' },
])
</script>

<template>
  <div v-if="password" class="strength" :data-score="score">
    <div class="bars" aria-hidden="true">
      <span v-for="i in 4" :key="i" class="bar" :class="{ on: i <= score }"></span>
    </div>
    <div class="strength-head">
      <span class="strength-label">强度：{{ STRENGTH_LABELS[score] }}</span>
      <ul class="rules">
        <li v-for="rule in rules" :key="rule.text" :class="{ ok: rule.ok }">
          <RayIcon :name="rule.ok ? 'check' : 'circle'" :size="14" />{{ rule.text }}
        </li>
      </ul>
    </div>
  </div>
</template>

<style scoped>
.strength {
  display: grid;
  gap: 6px;
  margin-top: -2px;
}

.bars {
  display: flex;
  gap: 4px;
}

.bar {
  flex: 1;
  height: 4px;
  border-radius: var(--radius-pill);
  background: var(--border-2);
  transition: background var(--fast);
}

.strength[data-score='1'] .bar.on { background: var(--danger); }
.strength[data-score='2'] .bar.on { background: var(--warn); }
.strength[data-score='3'] .bar.on { background: var(--accent); }
.strength[data-score='4'] .bar.on { background: var(--ok); }

.strength-head {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 14px;
  align-items: center;
}

.strength-label {
  font-size: 11px;
  color: var(--text-dim);
}

.rules {
  list-style: none;
  display: flex;
  flex-wrap: wrap;
  gap: 4px 12px;
}

.rules li {
  font-size: 11px;
  color: var(--text-dim);
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.rules li.ok {
  color: var(--ok);
}
</style>
