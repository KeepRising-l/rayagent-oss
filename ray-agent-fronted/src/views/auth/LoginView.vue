<script setup>
import { computed, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'

import AuthShell from '@/components/auth/AuthShell.vue'
import CaptchaField from '@/components/auth/CaptchaField.vue'
import RayButton from '@/components/ui/RayButton.vue'
import RayCheckbox from '@/components/ui/RayCheckbox.vue'
import RayIcon from '@/components/ui/RayIcon.vue'
import RayInput from '@/components/ui/RayInput.vue'
import { toast } from '@/composables/useToast'
import { useAuthStore } from '@/stores/auth'
import { isValidEmail } from '@/utils/password'

const auth = useAuthStore()
const route = useRoute()
const router = useRouter()

/**
 * 面试演示：构建时通过 .env.local 注入演示账号，登录页默认填好，点击「登录」即可进入。
 * 未注入时保持空表单，正式环境不受影响。
 */
const demoAccount = import.meta.env.VITE_DEMO_ACCOUNT || ''
const demoPassword = import.meta.env.VITE_DEMO_PASSWORD || ''
const demoPrefill = Boolean(demoAccount && demoPassword)

const form = reactive({
  account: demoPrefill ? demoAccount : '',
  password: demoPrefill ? demoPassword : '',
  remember: true,
  captchaId: '',
  captchaCode: '',
})

const errors = reactive({ account: '', password: '', captcha: '' })
const formError = ref('')
const capsLock = ref(false)
const captchaRef = ref(null)

const captchaNeeded = computed(() => auth.captchaRequired)

/** 只有构建时注入了演示账号才显示快捷填充，避免生产包暴露无意义的按钮。 */
const showTestAccount = demoPrefill

function fillTestAccount() {
  if (!demoPrefill) return
  form.account = demoAccount
  form.password = demoPassword
  errors.account = ''
  errors.password = ''
  formError.value = ''
}

/** 只有填的是邮箱才能带入「忘记密码」页，用户名不能当邮箱预填 */
const accountAsEmail = computed(() => {
  const account = form.account.trim()
  return account.includes('@') && isValidEmail(account) ? account : undefined
})

/** 账号可以是邮箱也可以是用户名：带 @ 才做邮箱格式校验 */
function accountError(value) {
  const account = value.trim()
  if (!account) return '请输入邮箱或用户名'
  if (account.includes('@') && !isValidEmail(account)) return '邮箱格式不正确'
  return ''
}

function validate() {
  errors.account = accountError(form.account)
  errors.password = form.password ? '' : '请输入密码'
  errors.captcha = captchaNeeded.value && !form.captchaCode.trim() ? '请输入图形验证码' : ''
  return !errors.account && !errors.password && !errors.captcha
}

/** 密码框大写锁定提醒（旧版没有，属于体验补齐） */
function onPasswordKey(event) {
  capsLock.value = typeof event.getModifierState === 'function' && event.getModifierState('CapsLock')
}

async function submit() {
  formError.value = ''
  if (!validate()) return

  try {
    await auth.login({
      account: form.account.trim(),
      password: form.password,
      captchaId: form.captchaId,
      captchaCode: form.captchaCode,
      remember: form.remember,
    })
    toast.success('登录成功，欢迎回来')
    const redirect = auth.isAdmin ? '/admin'
      : typeof route.query.redirect === 'string' && route.query.redirect.startsWith('/') && !route.query.redirect.startsWith('//')
      ? route.query.redirect
      : '/chat'
    router.replace(redirect)
  } catch (error) {
    formError.value = error.message || '登录失败，请稍后重试'
    // 验证码错误或本次失败后要求验证码：立即换一张，避免用户重复提交废码
    if (captchaNeeded.value) {
      captchaRef.value?.refresh()
    }
  }
}
</script>

<template>
  <AuthShell title="欢迎回来" subtitle="继续你的知识探索">
    <form class="login-form" novalidate :aria-busy="auth.loading ? 'true' : 'false'" @submit.prevent="submit">
      <div v-if="formError" class="form-alert" role="alert">
        <RayIcon name="alert" :size="14" />
        <span>{{ formError }}</span>
      </div>

      <RayInput
        v-model="form.account"
        label="账号 / 邮箱"
        type="text"
        placeholder="请输入账号或邮箱"
        autocomplete="username"
        maxlength="64"
        required
        :error="errors.account"
        @enter="submit"
        @blur="errors.account = accountError(form.account)"
      />

      <div class="password-block">
        <RouterLink class="forgot" :to="{ name: 'forgot', query: { email: accountAsEmail } }">
          忘记密码？
        </RouterLink>
        <RayInput
          v-model="form.password"
          label="密码"
          type="password"
          placeholder="请输入密码"
          autocomplete="current-password"
          required
          :error="errors.password"
          @enter="submit"
          @keydown="onPasswordKey"
        />
        <p v-if="capsLock" class="caps-hint" role="status">大写锁定已开启（Caps Lock）</p>
      </div>

      <CaptchaField
        v-if="captchaNeeded"
        ref="captchaRef"
        v-model="form.captchaCode"
        v-model:captcha-id="form.captchaId"
        :error="errors.captcha"
        @enter="submit"
      />

      <div class="form-row">
        <RayCheckbox v-model="form.remember">记住我（7 天内免登录）</RayCheckbox>
      </div>

      <RayButton type="submit" variant="primary" size="lg" block :loading="auth.loading">
        {{ auth.loading ? '登录中…' : '登录' }}
      </RayButton>

      <div class="form-foot">
        <span>
          还没有账号？
          <RouterLink class="link" :to="{ name: 'register' }">立即注册</RouterLink>
        </span>
        <button v-if="showTestAccount" class="link test-account" type="button" :disabled="auth.loading" @click="fillTestAccount">
          填充测试账号
        </button>
      </div>
    </form>
  </AuthShell>
</template>

<style scoped>
.login-form {
  display: grid;
  gap: 17px;
}

.password-block {
  position: relative;
  display: grid;
  gap: 7px;
}

/* 「忘记密码」浮在密码标签同一行右侧，对齐 111.html */
.forgot {
  position: absolute;
  top: 0;
  right: 0;
  font-size: 12px;
  color: var(--text-dim);
  cursor: pointer;
  line-height: 1.5;
}

.forgot:hover {
  color: var(--accent);
  text-decoration: none;
}

.caps-hint {
  margin: 0;
  font-size: 12px;
  color: var(--warn);
}

.form-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.link {
  font-size: 12px;
  color: var(--accent);
  font-weight: 600;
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
  animation: ray-fade-in var(--fast) both;
}

.form-foot {
  margin: 6px 0 0;
  display: flex;
  justify-content: center;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px 16px;
  text-align: center;
  font-size: 12px;
  color: var(--text-dim);
}

.test-account {
  padding: 0;
  border: none;
  background: none;
  cursor: pointer;
}

.test-account:disabled {
  opacity: 0.5;
  cursor: wait;
}
</style>
