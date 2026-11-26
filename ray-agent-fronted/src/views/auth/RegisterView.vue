<script setup>
import { computed, onUnmounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'

import { authApi } from '@/api/auth'
import AuthShell from '@/components/auth/AuthShell.vue'
import PasswordStrength from '@/components/auth/PasswordStrength.vue'
import RayButton from '@/components/ui/RayButton.vue'
import RayCheckbox from '@/components/ui/RayCheckbox.vue'
import RayIcon from '@/components/ui/RayIcon.vue'
import RayInput from '@/components/ui/RayInput.vue'
import { toast } from '@/composables/useToast'
import { useAuthStore } from '@/stores/auth'
import { isValidEmail, validatePassword } from '@/utils/password'

const auth = useAuthStore()
const router = useRouter()
const isDev = import.meta.env.DEV

const form = reactive({
  username: '',
  email: '',
  password: '',
  code: '',
  agree: false,
})

const errors = reactive({ username: '', email: '', password: '', code: '', agree: '' })
const formError = ref('')
const sending = ref(false)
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

function usernameError(value) {
  const name = value.trim()
  if (!name) return '请输入用户名'
  if (name.length > 32) return '用户名最多 32 个字符'
  // 登录时含 @ 的账号按邮箱查询，用户名带 @ 将无法用用户名登录
  if (name.includes('@')) return '用户名不能包含 @'
  if (/[\s\u0000-\u001f\u007f]/.test(name)) return '用户名不能包含空白或控制字符'
  return ''
}

function validate() {
  errors.username = usernameError(form.username)
  errors.email = !form.email.trim() ? '请输入邮箱' : isValidEmail(form.email) ? '' : '邮箱格式不正确'
  errors.password = validatePassword(form.password)
  errors.code = /^\d{6}$/.test(form.code.trim()) ? '' : '请输入 6 位数字验证码'
  errors.agree = form.agree ? '' : '请先阅读并同意用户协议'
  return Object.values(errors).every((message) => !message)
}

async function sendCode() {
  formError.value = ''
  if (!form.email.trim() || !isValidEmail(form.email)) {
    errors.email = '请先填写有效邮箱'
    return
  }
  errors.email = ''
  sending.value = true
  try {
    await authApi.sendRegisterCode(form.email.trim())
    toast.success('验证码已发送，请查收邮箱（5 分钟内有效）')
    startCountdown()
  } catch (error) {
    formError.value = error.message || '验证码发送失败'
  } finally {
    sending.value = false
  }
}

async function submit() {
  formError.value = ''
  if (!validate()) return
  try {
    await auth.register({
      username: form.username.trim(),
      email: form.email.trim(),
      password: form.password,
      code: form.code.trim(),
    })
    toast.success('注册成功，已自动登录')
    router.replace('/chat')
  } catch (error) {
    formError.value = error.message || '注册失败，请稍后重试'
  }
}
</script>

<template>
  <AuthShell title="注册" subtitle="创建账号后即可上传知识库、发起对话与模拟面试">
    <form class="register-form" novalidate :aria-busy="auth.loading ? 'true' : 'false'" @submit.prevent="submit">
      <div v-if="formError" class="form-alert" role="alert">
        <RayIcon name="alert" :size="14" />
        <span>{{ formError }}</span>
      </div>

      <RayInput
        v-model="form.username"
        label="用户名"
        placeholder="展示用用户名"
        autocomplete="nickname"
        maxlength="32"
        required
        :error="errors.username"
      />

      <RayInput
        v-model="form.email"
        label="邮箱"
        type="email"
        placeholder="you@example.com"
        autocomplete="username"
        required
        :error="errors.email"
        hint="注册后会向该邮箱发送 6 位验证码"
      />

      <div class="password-block">
        <RayInput
          v-model="form.password"
          label="密码"
          type="password"
          placeholder="至少 8 位，含字母和数字"
          autocomplete="new-password"
          required
          :error="errors.password"
        />
        <PasswordStrength :password="form.password" />
      </div>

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
        @enter="submit"
      />

      <div class="agree-block">
        <RayCheckbox v-model="form.agree">
          我已阅读并同意用户协议与隐私政策
        </RayCheckbox>
        <p v-if="errors.agree" class="agree-error" role="alert">{{ errors.agree }}</p>
      </div>

      <RayButton type="submit" variant="primary" size="lg" block :loading="auth.loading">
        {{ auth.loading ? '注册中…' : '注册并登录' }}
      </RayButton>

      <p class="form-foot">
        已有账号？
        <RouterLink class="link" :to="{ name: 'login' }">返回登录</RouterLink>
      </p>

      <p v-if="isDev" class="demo-tip">本地演示：未配置 SMTP 时，验证码会打印在后端控制台。</p>
    </form>
  </AuthShell>
</template>

<style scoped>
.register-form {
  margin-top: 20px;
  display: grid;
  gap: 15px;
}

.password-block {
  display: grid;
  gap: 6px;
}

.agree-block {
  display: grid;
  gap: 4px;
}

.agree-error {
  font-size: 12px;
  color: var(--danger);
}

.link {
  font-size: 13px;
  color: var(--accent);
}

.link:hover {
  text-decoration: underline;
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

.demo-tip {
  text-align: center;
  font-size: 11px;
  color: var(--text-dim);
  line-height: 1.6;
}
</style>
