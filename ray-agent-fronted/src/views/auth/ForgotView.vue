<script setup>
import { computed, onUnmounted, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'

import { authApi } from '@/api/auth'
import AuthShell from '@/components/auth/AuthShell.vue'
import PasswordStrength from '@/components/auth/PasswordStrength.vue'
import RayButton from '@/components/ui/RayButton.vue'
import RayIcon from '@/components/ui/RayIcon.vue'
import RayInput from '@/components/ui/RayInput.vue'
import { toast } from '@/composables/useToast'
import { isValidEmail, validatePassword } from '@/utils/password'

const route = useRoute()
const router = useRouter()

const step = ref(1)
const form = reactive({
  email: typeof route.query.email === 'string' ? route.query.email : '',
  code: '',
  password: '',
  confirm: '',
})

const errors = reactive({ email: '', code: '', password: '', confirm: '' })
const formError = ref('')
const sending = ref(false)
const submitting = ref(false)
const countdown = ref(0)
let timer = null

const codeButtonText = computed(() => (countdown.value > 0 ? `重新发送 ${countdown.value}s` : '发送验证码'))
const codeButtonDisabled = computed(() => countdown.value > 0 || sending.value)

function startCountdown() {
  countdown.value = 60
  clearInterval(timer)
  timer = setInterval(() => {
    countdown.value -= 1
    if (countdown.value <= 0) {
      clearInterval(timer)
      timer = null
    }
  }, 1000)
}

onUnmounted(() => clearInterval(timer))

async function sendCode() {
  formError.value = ''
  if (!form.email.trim() || !isValidEmail(form.email)) {
    errors.email = '请填写有效邮箱'
    return
  }
  errors.email = ''
  sending.value = true
  try {
    await authApi.sendResetCode(form.email.trim())
    // 后端对未注册邮箱同样返回成功，避免邮箱枚举；这里按同一文案提示
    toast.success('若该邮箱已注册，重置验证码已发送')
    step.value = 2
    startCountdown()
  } catch (error) {
    formError.value = error.message || '验证码发送失败'
  } finally {
    sending.value = false
  }
}

function validateReset() {
  errors.code = /^\d{6}$/.test(form.code.trim()) ? '' : '请输入 6 位数字验证码'
  errors.password = validatePassword(form.password)
  errors.confirm = form.confirm === form.password ? '' : '两次输入的密码不一致'
  return !errors.code && !errors.password && !errors.confirm
}

async function submitReset() {
  formError.value = ''
  if (!validateReset()) return
  submitting.value = true
  try {
    await authApi.resetPassword({
      email: form.email.trim(),
      code: form.code.trim(),
      password: form.password,
    })
    toast.success('密码已重置，请用新密码登录')
    router.replace({ name: 'login', query: { email: form.email.trim() } })
  } catch (error) {
    formError.value = error.message || '重置失败，请稍后重试'
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <AuthShell title="重置密码" subtitle="验证邮箱后设置新密码，重置成功会踢掉所有已登录设备">
    <ol class="steps" aria-label="重置步骤">
      <li :class="{ active: step === 1, done: step > 1 }">
        <span class="dot" aria-hidden="true">
          <RayIcon v-if="step > 1" name="check" :size="12" />
          <template v-else>1</template>
        </span>验证邮箱
      </li>
      <li :class="{ active: step === 2 }">
        <span class="dot" aria-hidden="true">2</span>设置新密码
      </li>
    </ol>

    <form class="forgot-form" novalidate @submit.prevent="step === 1 ? sendCode() : submitReset()">
      <div v-if="formError" class="form-alert" role="alert">
        <RayIcon name="alert" :size="14" />
        <span>{{ formError }}</span>
      </div>

      <RayInput
        v-model="form.email"
        label="注册邮箱"
        type="email"
        placeholder="you@example.com"
        autocomplete="username"
        required
        :disabled="step === 2"
        :error="errors.email"
        @enter="step === 1 && sendCode()"
      />

      <template v-if="step === 2">
        <RayInput
          v-model="form.code"
          label="邮箱验证码"
          placeholder="6 位验证码"
          autocomplete="one-time-code"
          inputmode="numeric"
          maxlength="6"
          required
          :error="errors.code"
          :trailing="codeButtonText"
          :trailing-disabled="codeButtonDisabled"
          :trailing-loading="sending"
          @trailing-click="sendCode"
        />

        <div class="password-block">
          <RayInput
            v-model="form.password"
            label="新密码"
            type="password"
            placeholder="至少 8 位，含字母和数字"
            autocomplete="new-password"
            required
            :error="errors.password"
          />
          <PasswordStrength :password="form.password" />
        </div>

        <RayInput
          v-model="form.confirm"
          label="确认新密码"
          type="password"
          placeholder="再输入一次新密码"
          autocomplete="new-password"
          required
          :error="errors.confirm"
        />
      </template>

      <RayButton v-if="step === 1" type="submit" variant="primary" size="lg" block :loading="sending">
        {{ sending ? '发送中…' : '发送重置验证码' }}
      </RayButton>

      <RayButton v-else type="submit" variant="primary" size="lg" block :loading="submitting">
        {{ submitting ? '提交中…' : '重置密码' }}
      </RayButton>

      <p class="form-foot">
        <RouterLink class="link" :to="{ name: 'login' }">返回登录</RouterLink>
        <span class="sep" aria-hidden="true">·</span>
        <RouterLink class="link" :to="{ name: 'register' }">注册新账号</RouterLink>
      </p>
    </form>
  </AuthShell>
</template>

<style scoped>
.steps {
  list-style: none;
  display: flex;
  gap: 18px;
  margin-top: 18px;
  font-size: 12px;
  color: var(--text-dim);
}

.steps li {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.dot {
  width: 18px;
  height: 18px;
  border-radius: 50%;
  display: grid;
  place-items: center;
  font-size: 11px;
  font-weight: 700;
  border: 1px solid var(--border-2);
  color: var(--text-dim);
}

.steps li.active {
  color: var(--accent);
}

.steps li.active .dot {
  border-color: var(--accent);
  background: var(--accent-soft);
  color: var(--accent);
}

.steps li.done .dot {
  border-color: color-mix(in srgb, var(--ok) 40%, transparent);
  background: color-mix(in srgb, var(--ok) 14%, transparent);
  color: var(--ok);
}

.forgot-form {
  margin-top: 16px;
  display: grid;
  gap: 15px;
}

.password-block {
  display: grid;
  gap: 6px;
}

.link {
  font-size: 13px;
  color: var(--accent);
}

.link:hover {
  text-decoration: underline;
}

.sep {
  margin: 0 8px;
  color: var(--text-dim);
}

.form-alert {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  padding: 10px 12px;
  border-radius: var(--radius-md);
  font-size: 13px;
  line-height: 1.5;
  color: var(--danger);
  background: color-mix(in srgb, var(--danger) 10%, transparent);
  border: 1px solid color-mix(in srgb, var(--danger) 30%, transparent);
}

.form-foot {
  text-align: center;
  font-size: 13px;
  color: var(--text-dim);
}
</style>
