<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'

import { authApi } from '@/api/auth'
import RayButton from '@/components/ui/RayButton.vue'
import RayCheckbox from '@/components/ui/RayCheckbox.vue'
import RayInput from '@/components/ui/RayInput.vue'
import MemoryPanel from '@/components/settings/MemoryPanel.vue'
import AssistantProfileSettings from '@/components/settings/AssistantProfileSettings.vue'
import UserAvatar from '@/components/ui/UserAvatar.vue'
import { toast } from '@/composables/useToast'
import { useAuthStore } from '@/stores/auth'
import { useLlmStore } from '@/stores/llm'
import { useUiStore } from '@/stores/ui'
import { AVATAR_PRESETS, avatarPreset } from '@/utils/avatars'
import { PASSWORD_MAX, PASSWORD_MIN, validatePassword } from '@/utils/password'

const auth = useAuthStore()
const llm = useLlmStore()
const ui = useUiStore()
const router = useRouter()

/* ── 模型服务（BYOK）：自带对话模型 url/key/模型名 ── */

const llmBaseUrl = ref('')
const llmApiKey = ref('')
const llmModel = ref('')
const llmConfigured = ref(false)
const personalConfigured = ref(false)
const usingSystemDefault = ref(false)
const systemDefaultModel = ref('')
const llmMaskedKey = ref('')
const savingLlm = ref(false)
const testingLlm = ref(false)
const testResult = ref(null) // { ok, message }
const llmModels = ref([])
const loadingModels = ref(false)

/** 厂商预设：点一下填 URL + 模型名建议 */
const LLM_PRESETS = [
  { name: 'DeepSeek 官方', url: 'https://api.deepseek.com', model: 'deepseek-chat' },
  { name: 'OpenAI 官方', url: 'https://api.openai.com/v1', model: 'gpt-4.1-mini' },
  { name: '智谱 GLM', url: 'https://open.bigmodel.cn/api/paas/v4', model: 'glm-4-flash' },
  { name: 'Kimi', url: 'https://api.moonshot.cn/v1', model: 'moonshot-v1-8k' },
  { name: '通义千问', url: 'https://dashscope.aliyuncs.com/compatible-mode/v1', model: 'qwen-plus' },
]

function applyPreset(preset) {
  llmBaseUrl.value = preset.url
  llmModel.value = preset.model
  testResult.value = null
}

/** 拉取模型列表：成功后渲染成可点选的 pills */
async function fetchLlmModels() {
  loadingModels.value = true
  try {
    const data = await authApi.llmModels({ baseUrl: llmBaseUrl.value, apiKey: llmApiKey.value })
    llmModels.value = data.models || []
  } catch (error) {
    toast.error(error.message || '拉取模型列表失败')
  } finally {
    loadingModels.value = false
  }
}

async function loadLlmConfig() {
  try {
    await llm.ensureLoaded()
    if (llm.configured !== null) {
      llmConfigured.value = Boolean(llm.configured)
      personalConfigured.value = Boolean(llm.personalConfigured)
      usingSystemDefault.value = Boolean(llm.usingSystemDefault)
      systemDefaultModel.value = llm.systemDefaultModel || ''
      llmBaseUrl.value = llm.baseUrl || ''
      llmModel.value = llm.model || ''
      llmMaskedKey.value = llm.maskedKey || ''
      llmApiKey.value = ''
      return
    }
    const view = await authApi.llmConfig()
    llm.applySaved(view)
    llmConfigured.value = Boolean(view.configured)
    personalConfigured.value = Boolean(view.personalConfigured)
    usingSystemDefault.value = Boolean(view.usingSystemDefault)
    systemDefaultModel.value = view.systemDefaultModel || ''
    llmBaseUrl.value = view.baseUrl || ''
    llmModel.value = view.model || ''
    llmMaskedKey.value = view.apiKeyMasked || ''
    llmApiKey.value = ''
  } catch {
    // 静默：设置页其他功能不依赖它
  }
}

async function saveLlmConfig() {
  savingLlm.value = true
  try {
    const view = await authApi.saveLlmConfig({
      baseUrl: llmBaseUrl.value,
      apiKey: llmApiKey.value,
      model: llmModel.value,
    })
    llm.applySaved(view)
    llmConfigured.value = Boolean(view.configured)
    personalConfigured.value = Boolean(view.personalConfigured ?? view.configured)
    usingSystemDefault.value = Boolean(view.usingSystemDefault)
    systemDefaultModel.value = view.systemDefaultModel || ''
    llmMaskedKey.value = view.apiKeyMasked || ''
    llmBaseUrl.value = view.baseUrl || ''
    llmModel.value = view.model || ''
    llmApiKey.value = ''
    testResult.value = null
    toast.success('模型服务配置已保存')
  } catch (error) {
    toast.error(error.message || '保存失败')
  } finally {
    savingLlm.value = false
  }
}

async function resetLlmConfig() {
  savingLlm.value = true
  try {
    const view = await authApi.saveLlmConfig({ baseUrl: '', apiKey: '', model: '', reset: true })
    const fallbackView = view || { configured: false, personalConfigured: false, usingSystemDefault: false, baseUrl: '', model: '', apiKeyMasked: '' }
    llm.applySaved(fallbackView)
    llmConfigured.value = Boolean(fallbackView.configured)
    personalConfigured.value = Boolean(fallbackView.personalConfigured)
    usingSystemDefault.value = Boolean(fallbackView.usingSystemDefault)
    systemDefaultModel.value = fallbackView.systemDefaultModel || ''
    llmMaskedKey.value = fallbackView.apiKeyMasked || ''
    llmBaseUrl.value = fallbackView.baseUrl || ''
    llmModel.value = fallbackView.model || ''
    llmApiKey.value = ''
    testResult.value = null
    toast.info('已清除个人模型服务配置')
  } catch (error) {
    toast.error(error.message || '重置失败')
  } finally {
    savingLlm.value = false
  }
}

async function testLlmConfig() {
  testingLlm.value = true
  testResult.value = null
  try {
    const data = await authApi.testLlmConfig({
      baseUrl: llmBaseUrl.value,
      apiKey: llmApiKey.value,
      model: llmModel.value,
    })
    testResult.value = data
  } catch (error) {
    testResult.value = { ok: false, message: error.message || '测试失败' }
  } finally {
    testingLlm.value = false
  }
}

onMounted(loadLlmConfig)

const ROLE_LABEL = { ADMIN: '管理员', USER: '普通用户' }

/* ── 用户头像：上传自定义图片或选择预设 ── */
const savingAvatar = ref(false)
const userAvatarInput = ref(null)
async function uploadUserAvatar(event) {
  const file = event.target.files?.[0]
  event.target.value = ''
  if (!file || savingAvatar.value) return
  if (!/\.(png|jpe?g|gif)$/i.test(file.name) || !file.size || file.size > 5 * 1024 * 1024) {
    toast.error('请选择不超过5MB的PNG、JPEG或GIF图片'); return
  }
  savingAvatar.value = true
  try { await auth.uploadAvatar(file); toast.success('你的头像已更新') }
  catch(error) { toast.error(error.message || '头像上传失败') }
  finally { savingAvatar.value = false }
}

const initialLetter = computed(() =>
  (auth.user?.nickname || auth.user?.username || 'U').slice(0, 1).toUpperCase(),
)

function isSelected(preset) {
  return (auth.user?.avatar || '') === preset.id
}

async function pickAvatar(preset) {
  if (savingAvatar.value || isSelected(preset)) return
  savingAvatar.value = true
  try {
    await auth.selectAvatarPreset(preset.id)
    toast.success(`头像已换成「${preset.name}」`)
  } catch (error) {
    toast.error(error?.message || '头像保存失败')
  } finally {
    savingAvatar.value = false
  }
}

/* ── 昵称：默认纯文字展示，点「更换」才进入无边框编辑态 ── */
const editingNickname = ref(false)
const nicknameDraft = ref('')
const nicknameInputRef = ref(null)
const savingNickname = ref(false)
/** blur 与 保存/取消 竞态标记：取消后失焦不再自动保存 */
let nicknameOp = 'none'

const nicknameText = computed(() => auth.user?.nickname || '')

function startEditNickname() {
  nicknameDraft.value = auth.user?.nickname || ''
  nicknameOp = 'none'
  editingNickname.value = true
  nextTick(() => nicknameInputRef.value?.focus())
}

function cancelEditNickname() {
  nicknameOp = 'cancel'
  editingNickname.value = false
}

async function saveNickname() {
  if (nicknameOp === 'cancel') {
    nicknameOp = 'none'
    return
  }
  if (savingNickname.value) return
  const value = nicknameDraft.value.trim()
  if (value === nicknameText.value) {
    editingNickname.value = false
    return
  }
  savingNickname.value = true
  try {
    await auth.updateProfile({ nickname: value })
    editingNickname.value = false
    toast.success(value ? '昵称已更新' : '已恢复显示用户名')
  } catch (error) {
    toast.error(error?.message || '昵称保存失败')
  } finally {
    savingNickname.value = false
  }
}

/* ── 换绑邮箱 ── */
const newEmail = ref('')
const emailCode = ref('')
const sendingCode = ref(false)
const changingEmail = ref(false)
const codeCooldown = ref(0)
let cooldownTimer = null
const currentPassword = ref('')
const newPassword = ref('')
const changingPassword = ref(false)

const EMAIL_RE = /^[A-Za-z0-9+_.-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}$/

function startCooldown() {
  codeCooldown.value = 60
  cooldownTimer = setInterval(() => {
    codeCooldown.value -= 1
    if (codeCooldown.value <= 0) clearInterval(cooldownTimer)
  }, 1000)
}

async function sendCode() {
  const email = newEmail.value.trim()
  if (!EMAIL_RE.test(email)) {
    toast.error('请填写有效的新邮箱地址')
    return
  }
  if (sendingCode.value || codeCooldown.value > 0) return
  sendingCode.value = true
  try {
    await auth.sendEmailChangeCode(email)
    toast.success(`验证码已发送到 ${email}，5 分钟内有效`)
    startCooldown()
  } catch (error) {
    toast.error(error?.message || '验证码发送失败')
  } finally {
    sendingCode.value = false
  }
}

async function confirmChangeEmail() {
  const email = newEmail.value.trim()
  const code = emailCode.value.trim()
  if (!EMAIL_RE.test(email)) {
    toast.error('请填写有效的新邮箱地址')
    return
  }
  if (!code) {
    toast.error('请输入验证码')
    return
  }
  changingEmail.value = true
  try {
    await auth.changeEmail({ email, code })
    newEmail.value = ''
    emailCode.value = ''
    clearInterval(cooldownTimer)
    codeCooldown.value = 0
    toast.success('邮箱已换绑，之后可用新邮箱登录')
  } catch (error) {
    toast.error(error?.message || '换绑失败')
  } finally {
    changingEmail.value = false
  }
}

async function confirmChangePassword() {
  if (!currentPassword.value) {
    toast.error('请输入当前密码')
    return
  }
  const pwdError = validatePassword(newPassword.value)
  if (pwdError) {
    toast.error(pwdError)
    return
  }
  changingPassword.value = true
  try {
    await authApi.changePassword({
      currentPassword: currentPassword.value,
      newPassword: newPassword.value,
    })
    currentPassword.value = ''
    newPassword.value = ''
    toast.success('密码修改成功')
  } catch (error) {
    toast.error(error?.message || '修改密码失败')
  } finally {
    changingPassword.value = false
  }
}

async function logout() {
  await auth.logout()
  router.replace({ name: 'login' })
}

onBeforeUnmount(() => clearInterval(cooldownTimer))
</script>

<template>
  <div class="settings">
    <AssistantProfileSettings />
    <section class="card glass">
      <h2 class="card-title">账号资料</h2>

      <dl class="info">
        <div><dt>用户名</dt><dd>{{ auth.user?.username || '—' }}</dd></div>
        <div><dt>角色</dt><dd>{{ ROLE_LABEL[auth.user?.role] || '—' }}</dd></div>
        <div><dt>用户 ID</dt><dd>{{ auth.user?.userId ?? '—' }}</dd></div>
      </dl>

      <div class="row">
        <div class="row-label">
          <span>头像</span>
          <small>上传自己的图片，或选择一个色块头像</small>
        </div>
        <div class="user-avatar-controls">
          <div class="user-avatar-upload">
            <UserAvatar :size="48" />
            <RayButton size="sm" :loading="savingAvatar" @click="userAvatarInput?.click()">上传自定义头像</RayButton>
            <input ref="userAvatarInput" class="user-avatar-input" type="file" accept=".png,.jpg,.jpeg,.gif" aria-label="选择我的头像图片" @change="uploadUserAvatar" />
          </div>
          <p class="hint-line">PNG、JPEG或GIF，最大5MB，自动裁为方形；GIF使用第一帧。选择下方色块可恢复预设头像。</p>
          <p v-if="auth.avatarError" class="hint-line" role="alert">{{ auth.avatarError }} <button type="button" @click="auth.loadAvatar({force:true})">重试加载</button></p>
        <div class="avatar-picker" role="radiogroup" aria-label="选择头像">
          <button
            v-for="preset in AVATAR_PRESETS"
            :key="preset.id"
            type="button"
            class="avatar-option"
            role="radio"
            :aria-checked="isSelected(preset) ? 'true' : 'false'"
            :class="{ active: isSelected(preset) }"
            :disabled="savingAvatar"
            :style="{ background: preset.css }"
            :title="preset.name"
            @click="pickAvatar(preset)"
          >
            {{ initialLetter }}
          </button>
        </div>
        </div>
      </div>

      <div class="row">
        <div class="row-label">
          <span>昵称</span>
          <small>{{ nicknameText ? '侧边栏优先显示昵称' : '未设置，当前显示用户名' }}</small>
        </div>
        <!-- 非编辑态：纯文字 + 更换按钮，没有输入框 -->
        <div v-if="!editingNickname" class="nickname-line">
          <span class="nickname-value">{{ nicknameText || auth.user?.username }}</span>
          <RayButton size="sm" @click="startEditNickname">更换</RayButton>
        </div>
        <!-- 编辑态：无边框下划线输入，干净且明确是临时状态 -->
        <div v-else class="nickname-line">
          <input
            ref="nicknameInputRef"
            v-model="nicknameDraft"
            class="nickname-edit"
            :maxlength="20"
            placeholder="怎么称呼你？留空恢复用户名"
            @keydown.enter.prevent="saveNickname"
            @keydown.esc="cancelEditNickname"
            @blur="saveNickname"
          />
          <RayButton size="sm" variant="brand" :loading="savingNickname" @click="saveNickname">
            保存
          </RayButton>
          <button class="cancel-btn" type="button" @mousedown.prevent @click="cancelEditNickname">
            取消
          </button>
        </div>
      </div>

      <div class="row">
        <div class="row-label">
          <span>当前邮箱</span>
          <small>登录账号之一，换绑在下方操作</small>
        </div>
        <span class="email-static">{{ auth.user?.email || '—' }}</span>
      </div>
    </section>

    <section class="card glass">
      <h2 class="card-title">换绑邮箱</h2>
      <p class="hint-line">验证码会发送到<b>新邮箱</b>；换绑成功后即可用新邮箱登录。</p>
      <RayInput
        v-model="newEmail"
        label="新邮箱"
        type="email"
        bare
        placeholder="new@example.com"
        :trailing="codeCooldown > 0 ? `${codeCooldown}s 后重发` : '发送验证码'"
        :trailing-disabled="codeCooldown > 0 || sendingCode"
        :trailing-loading="sendingCode"
        @trailing-click="sendCode"
      />
      <RayInput
        v-model="emailCode"
        label="验证码"
        inputmode="numeric"
        bare
        :maxlength="6"
        placeholder="6 位数字"
        @enter="confirmChangeEmail"
      />
      <div class="row">
        <div class="row-label">
          <span>确认换绑</span>
          <small>换绑后旧邮箱不再关联本账号</small>
        </div>
        <RayButton :loading="changingEmail" @click="confirmChangeEmail">确认换绑</RayButton>
      </div>
    </section>

    <section class="card glass">
      <h2 class="card-title">修改密码</h2>
      <p class="hint-line">无需邮箱验证码，校验当前密码后即可更新登录密码（{{ PASSWORD_MIN }}~{{ PASSWORD_MAX }} 位，须含字母与数字，不能为常见弱密码）。</p>
      <RayInput
        v-model="currentPassword"
        label="当前密码"
        type="password"
        bare
        placeholder="输入当前登录密码"
      />
      <RayInput
        v-model="newPassword"
        label="新密码"
        type="password"
        bare
        :placeholder="`${PASSWORD_MIN}~${PASSWORD_MAX} 位，须含字母与数字`"
        @enter="confirmChangePassword"
      />
      <div class="row">
        <div class="row-label">
          <span>更新密码</span>
          <small>修改后立即生效</small>
        </div>
        <RayButton :loading="changingPassword" @click="confirmChangePassword">确认修改</RayButton>
      </div>
    </section>

    <section class="card glass">
      <h2 class="card-title">外观</h2>
      <div class="row no-border">
        <div class="row-label">
          <span>动态视频背景</span>
          <small>默认关闭（静态背景）。开启后主界面使用动态背景；登录/注册页始终静态</small>
        </div>
        <RayCheckbox
          :model-value="ui.background"
          @update:model-value="ui.toggleBackground()"
        >
          {{ ui.background ? '已开启' : '已关闭' }}
        </RayCheckbox>
      </div>
    </section>

    <section class="card glass">
      <h2 class="card-title">模型服务</h2>
      <div class="row no-border">
        <div class="row-label">
          <span>快速回答</span>
          <small>自动识别优先简洁作答，仍可按需联网检索；关闭后恢复模型默认思考。智能问答与知识库模式不受影响。偏好保存在当前浏览器。</small>
        </div>
        <RayCheckbox :model-value="ui.fastReply" @update:model-value="ui.setFastReply($event)">
          {{ ui.fastReply ? '已开启' : '已关闭' }}
        </RayCheckbox>
      </div>
      <p v-if="usingSystemDefault" class="llm-default-banner" role="status">
        当前已启用平台默认对话模型（<code>{{ systemDefaultModel || '默认模型' }}</code>），可直接开始对话；下方可配置个人 BYOK 覆盖。
      </p>
      <p class="llm-intro">
        填写你自己的对话模型 API 地址与 Key（兼容 OpenAI 接口格式，如 DeepSeek / OpenAI / 智谱官方），
        对话、面试与检索改写都会使用这份配置；API URL、Key 与模型名均为必填。联网搜索与知识库向量化由系统单独提供。
      </p>

      <div class="llm-presets" role="list" aria-label="厂商预设">
        <button
          v-for="preset in LLM_PRESETS"
          :key="preset.name"
          type="button"
          class="llm-preset-pill"
          @click="applyPreset(preset)"
        >
          {{ preset.name }}
        </button>
      </div>

      <div class="row no-border">
        <div class="row-label">
          <span>API URL</span>
          <small>以 http(s):// 开头，如 https://api.deepseek.com</small>
        </div>
        <div class="llm-fields">
          <RayInput
            v-model="llmBaseUrl"
            bare
            placeholder="https://api.deepseek.com"
            autocomplete="off"
          />
          <RayInput
            v-model="llmApiKey"
            bare
            type="password"
            :placeholder="personalConfigured ? `已配置 ${llmMaskedKey}（留空保持不变）` : 'sk-…'"
            autocomplete="new-password"
          />
          <RayInput v-model="llmModel" bare placeholder="模型名（必填，如 deepseek-chat）" autocomplete="off" />
          <button type="button" class="llm-models-btn" :disabled="loadingModels" @click="fetchLlmModels">
            {{ loadingModels ? '拉取中…' : '拉取该服务的模型列表' }}
          </button>
          <div v-if="llmModels.length" class="llm-model-pills" role="list" aria-label="可用模型">
            <button
              v-for="m in llmModels"
              :key="m"
              type="button"
              class="llm-model-pill"
              :class="{ active: llmModel === m }"
              @click="llmModel = m"
            >
              {{ m }}
            </button>
          </div>
        </div>
      </div>

      <p v-if="testResult" class="llm-test-result" :class="testResult.ok ? 'is-ok' : 'is-fail'" role="status">
        {{ testResult.ok ? '✓' : '✕' }} {{ testResult.message }}
      </p>

      <div class="llm-actions">
        <RayButton variant="brand" :loading="testingLlm" :disabled="savingLlm" @click="testLlmConfig">
          测试连接
        </RayButton>
        <RayButton variant="primary" :loading="savingLlm" :disabled="testingLlm" @click="saveLlmConfig">
          保存
        </RayButton>
        <RayButton v-if="personalConfigured" variant="ghost" :disabled="savingLlm || testingLlm" @click="resetLlmConfig">
          清除个人配置
        </RayButton>
      </div>
    </section>

    <section v-if="!auth.isAdmin" class="card glass">
      <MemoryPanel />
    </section>

    <section class="card glass">
      <h2 class="card-title">退出登录</h2>
      <div class="row no-border">
        <div class="row-label">
          <span>退出当前设备</span>
          <small>会吊销当前令牌，其他设备不受影响</small>
        </div>
        <RayButton variant="danger" @click="logout">退出登录</RayButton>
      </div>
    </section>
  </div>
</template>

<style scoped>
.settings {
  flex: 1;
  overflow: auto;
  padding: 20px;
  display: grid;
  gap: 16px;
  align-content: start;
  max-width: 760px;
  width: 100%;
}

.llm-intro {
  font-size: 12.5px;
  color: var(--text-muted);
  line-height: 1.7;
  margin-bottom: 12px;
}

.llm-default-banner {
  margin: 4px 0 8px;
  padding: 8px 12px;
  border-radius: var(--radius-sm);
  border: 1px solid color-mix(in srgb, var(--accent) 32%, transparent);
  background: color-mix(in srgb, var(--accent) 10%, transparent);
  font-size: 12.5px;
  line-height: 1.6;
  color: var(--text);
}

.llm-default-banner code {
  font-family: var(--mono);
  font-size: 12px;
}

.llm-fields {
  display: grid;
  gap: 10px;
  min-width: 260px;
}

.llm-test-result {
  font-size: 13px;
  margin: 4px 0 0;
}

.llm-test-result.is-ok { color: var(--ok); }
.llm-test-result.is-fail { color: var(--danger); }

.llm-presets {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 12px;
}

.llm-preset-pill,
.llm-model-pill {
  padding: 3px 12px;
  border-radius: var(--radius-pill);
  border: 1px solid var(--border-2);
  background: var(--input-bg);
  color: var(--text-muted);
  font-size: 12px;
  transition: color var(--fast), border-color var(--fast), background var(--fast);
}

.llm-preset-pill:hover,
.llm-model-pill:hover {
  color: var(--accent);
  border-color: color-mix(in srgb, var(--accent) 40%, transparent);
}

.llm-model-pill.active {
  color: var(--accent);
  border-color: var(--accent);
  background: var(--accent-soft);
}

.llm-models-btn {
  justify-self: start;
  font-size: 12px;
  color: var(--text-muted);
  text-decoration: underline;
  text-underline-offset: 2px;
}

.llm-models-btn:hover:not(:disabled) {
  color: var(--accent);
}

.llm-models-btn:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.llm-model-pills {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  max-height: 132px;
  overflow: auto;
}

.llm-actions {
  display: flex;
  gap: 10px;
  margin-top: 14px;
}

.card {
  border-radius: var(--radius-lg);
  padding: 18px 20px;
  display: grid;
  gap: 12px;
  box-shadow: var(--shadow-lv2);
}

.card-title {
  font-size: 14px;
  font-weight: 650;
}

.row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  flex-wrap: wrap;
  padding-top: 10px;
  border-top: 1px solid var(--border);
}

.row.no-border {
  border-top: none;
  padding-top: 0;
}

.row-label {
  display: grid;
  gap: 2px;
}

.row-label span {
  font-size: 13px;
}

.row-label small {
  font-size: 12px;
  color: var(--text-dim);
}

.info {
  display: grid;
  gap: 8px;
  font-size: 13px;
}

.info > div {
  display: flex;
  gap: 12px;
}

.info dt {
  width: 72px;
  flex: none;
  color: var(--text-dim);
}

.info dd {
  color: var(--text);
  word-break: break-all;
}

/* ── 头像选择器：渐变色块 + 首字母 ── */
.user-avatar-controls {display:flex;flex-direction:column;gap:10px;min-width:0;}
.user-avatar-upload {display:flex;align-items:center;gap:12px;flex-wrap:wrap;}
.user-avatar-input {display:none;}
.avatar-picker {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}

.avatar-option {
  width: 40px;
  height: 40px;
  border-radius: 50%;
  display: grid;
  place-items: center;
  font-size: 15px;
  font-weight: 650;
  color: rgba(40, 45, 54, 0.82);
  border: 2px solid #ffffff;
  box-shadow: 0 0 0 1px var(--border-2);
  transition: transform var(--fast), box-shadow var(--fast);
}

.avatar-option:hover {
  transform: translateY(-1px);
  box-shadow: 0 0 0 1px var(--border-strong);
}

.avatar-option.active {
  box-shadow: 0 0 0 2px var(--accent);
  transform: translateY(-1px);
}

/* ── 昵称：文字 + 更换按钮 / 无边框编辑态 ── */
.nickname-line {
  display: flex;
  align-items: center;
  gap: 10px;
  min-height: 32px;
}

.nickname-value {
  font-size: 14px;
  color: var(--text);
}

.nickname-edit {
  width: 220px;
  padding: 4px 2px;
  font-size: 14px;
  color: var(--text);
  background: transparent;
  border: none;
  border-bottom: 1px solid var(--border-strong);
  outline: none;
  transition: box-shadow var(--fast), border-color var(--fast);
}

.nickname-edit:focus {
  border-bottom-color: transparent;
  box-shadow: 0 1px 0 0 var(--accent);
}

.nickname-edit::placeholder {
  color: var(--text-dim);
}

.cancel-btn {
  font-size: 13px;
  color: var(--text-dim);
  padding: 4px 6px;
  border-radius: var(--radius-sm);
  transition: color var(--fast), background var(--fast);
}

.cancel-btn:hover {
  color: var(--text);
  background: var(--hover);
}

.email-static {
  font-size: 13px;
  color: var(--text);
  word-break: break-all;
}

.hint-line {
  font-size: 12px;
  color: var(--text-dim);
}

.hint-line b {
  color: var(--text-muted);
}

@media (max-width: 640px) {
  .settings {
    padding: 14px calc(12px + var(--safe-right)) calc(24px + var(--safe-bottom))
      calc(12px + var(--safe-left));
    gap: 12px;
  }

  .card {
    padding: 14px 14px;
  }

  .llm-fields {
    width: 100%;
    min-width: 0;
  }

  .llm-actions {
    flex-wrap: wrap;
  }

  .nickname-line {
    flex-wrap: wrap;
    width: 100%;
  }

  .nickname-edit {
    flex: 1 1 160px;
    min-width: 0;
  }
}
</style>
