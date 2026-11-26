<script setup>
import { ref, watch } from 'vue'
import AdminStatusBadge from '@/components/admin/AdminStatusBadge.vue'
import ConfirmDialog from '@/components/admin/ConfirmDialog.vue'
import RayButton from '@/components/ui/RayButton.vue'
import { toast } from '@/composables/useToast'
import { useAdminStore } from '@/stores/admin'
import { useAuthStore } from '@/stores/auth'
import { fmtTime } from '@/utils/format'
import { PASSWORD_MAX, PASSWORD_MIN, validatePassword } from '@/utils/password'

/**
 * 用户管理面板（支持启用/禁用、重置密码、切换角色、解除登录锁定）
 */
const admin = useAdminStore()
const auth = useAuthStore()

const keyword = ref(admin.usersKeyword)
const status = ref(admin.usersStatus)

watch(
  () => [admin.usersKeyword, admin.usersStatus],
  ([nextKeyword, nextStatus]) => {
    keyword.value = nextKeyword
    status.value = nextStatus
  },
)

function onSearch() {
  admin.searchUsers({ keyword: keyword.value.trim(), status: status.value })
}

function onReset() {
  keyword.value = ''
  status.value = ''
  admin.searchUsers({ keyword: '', status: '' })
}

function isSelf(user) {
  return auth.user?.userId === user?.id
}

// ── 启用 / 禁用 ──
const pending = ref(null)
const selfBlocked = ref(false)

function askToggle(user) {
  if (user.status === 'DISABLED') {
    admin.changeUserStatus(user.id, 'ACTIVE')
    return
  }
  if (isSelf(user)) {
    pending.value = user
    selfBlocked.value = true
    return
  }
  pending.value = user
  selfBlocked.value = false
}

async function confirmToggle() {
  const user = pending.value
  if (!user || selfBlocked.value) {
    pending.value = null
    return
  }
  const ok = await admin.changeUserStatus(user.id, 'DISABLED')
  if (ok) {
    pending.value = null
    selfBlocked.value = false
  }
}

function closeDialog() {
  pending.value = null
  selfBlocked.value = false
}

// ── 角色切换（USER <-> ADMIN） ──
async function toggleRole(user) {
  const currentRole = String(user.role || 'USER').toUpperCase()
  const nextRole = currentRole === 'ADMIN' ? 'USER' : 'ADMIN'
  if (nextRole === 'USER' && isSelf(user)) {
    toast.warning('不能取消当前登录管理员自身的管理员权限')
    return
  }
  await admin.changeUserRole(user.id, nextRole)
}

// ── 重置密码弹窗 ──
const resetTarget = ref(null)
const newPassword = ref('')
const resetError = ref('')

function openResetDialog(user) {
  resetTarget.value = user
  newPassword.value = ''
  resetError.value = ''
}

function closeResetDialog() {
  resetTarget.value = null
  newPassword.value = ''
  resetError.value = ''
}

function generateRandomPassword() {
  const letters = 'abcdefghjkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ'
  const digits = '23456789'
  const all = letters + digits
  let pwd = 'Ray' + digits[Math.floor(Math.random() * digits.length)]
  for (let i = 0; i < 8; i++) {
    pwd += all[Math.floor(Math.random() * all.length)]
  }
  newPassword.value = pwd
  resetError.value = ''
}

async function copyPassword() {
  if (!newPassword.value) return
  try {
    await navigator.clipboard?.writeText(newPassword.value)
    toast.success('新密码已复制到剪贴板')
  } catch {
    toast.info(`新密码：${newPassword.value}`)
  }
}

async function submitResetPassword() {
  const pwd = newPassword.value.trim()
  const pwdError = validatePassword(pwd)
  if (pwdError) {
    resetError.value = pwdError
    return
  }
  resetError.value = ''
  const ok = await admin.resetUserPassword(resetTarget.value.id, pwd)
  if (ok) {
    closeResetDialog()
  }
}
</script>

<template>
  <section class="panel-body" aria-label="用户管理">
    <!-- 搜索工具条 -->
    <form class="toolbar" role="search" @submit.prevent="onSearch">
      <label class="field">
        <span class="field-label">关键字</span>
        <input
          v-model="keyword"
          class="control"
          type="search"
          placeholder="搜索用户名 / 邮箱"
          aria-label="按用户名或邮箱搜索用户"
        />
      </label>

      <label class="field">
        <span class="field-label">状态</span>
        <select v-model="status" class="control" aria-label="按账号状态筛选">
          <option value="">全部状态</option>
          <option value="ACTIVE">正常</option>
          <option value="DISABLED">禁用</option>
        </select>
      </label>

      <div class="toolbar-actions">
        <RayButton type="submit" variant="primary" size="sm" :loading="admin.usersLoading">查询</RayButton>
        <RayButton size="sm" @click="onReset">重置</RayButton>
      </div>
    </form>

    <p v-if="admin.usersError" class="state error" role="alert">{{ admin.usersError }}</p>

    <div class="table-scroll">
      <table class="data-table">
        <caption class="sr-only">用户列表，按注册顺序倒序排列</caption>
        <thead>
          <tr>
            <th scope="col">ID</th>
            <th scope="col">用户名</th>
            <th scope="col">邮箱</th>
            <th scope="col">角色</th>
            <th scope="col">状态</th>
            <th scope="col">注册时间</th>
            <th scope="col">最近登录</th>
            <th scope="col">操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-if="admin.usersLoading">
            <td colspan="8" class="state">加载中…</td>
          </tr>
          <tr v-else-if="!admin.users.length">
            <td colspan="8" class="state">暂无用户</td>
          </tr>
          <template v-else>
            <tr v-for="user in admin.users" :key="user.id">
              <td class="mono">{{ user.id }}</td>
              <td>{{ user.username || '—' }}</td>
              <td>{{ user.email || '—' }}</td>
              <td><AdminStatusBadge :value="user.role || 'USER'" /></td>
              <td><AdminStatusBadge :value="user.status" /></td>
              <td class="nowrap">{{ fmtTime(user.createdAt) }}</td>
              <td class="nowrap">{{ fmtTime(user.lastLoginAt) }}</td>
              <td>
                <div class="row-actions">
                  <RayButton
                    size="sm"
                    :aria-label="`重置用户 ${user.username || user.id} 的密码`"
                    @click="openResetDialog(user)"
                  >
                    重置密码
                  </RayButton>
                  <RayButton
                    size="sm"
                    :disabled="admin.userActionBusy || (isSelf(user) && String(user.role).toUpperCase() === 'ADMIN')"
                    :title="isSelf(user) ? '不能降级当前登录管理员自己' : ''"
                    @click="toggleRole(user)"
                  >
                    {{ String(user.role).toUpperCase() === 'ADMIN' ? '设为普通用户' : '设为管理员' }}
                  </RayButton>
                  <RayButton
                    size="sm"
                    :disabled="admin.userActionBusy"
                    title="清除该账号连续输错密码导致的 15 分钟登录锁定"
                    @click="admin.unlockUser(user.id)"
                  >
                    解锁登录
                  </RayButton>
                  <RayButton
                    size="sm"
                    :variant="user.status === 'DISABLED' ? 'brand' : 'danger'"
                    :aria-label="`${user.status === 'DISABLED' ? '启用' : '禁用'}用户 ${user.username || user.id}`"
                    @click="askToggle(user)"
                  >
                    {{ user.status === 'DISABLED' ? '启用' : '禁用' }}
                  </RayButton>
                </div>
              </td>
            </tr>
          </template>
        </tbody>
      </table>
    </div>

    <div class="pager">
      <span class="pager-info" aria-live="polite">
        第 {{ admin.usersPage }} / {{ admin.usersTotalPages }} 页 · 共 {{ admin.usersTotal }} 条
      </span>
      <div class="pager-actions">
        <RayButton
          size="sm"
          :disabled="admin.usersLoading || admin.usersPage <= 1"
          aria-label="上一页"
          @click="admin.changeUsersPage(admin.usersPage - 1)"
        >
          上一页
        </RayButton>
        <RayButton
          size="sm"
          :disabled="admin.usersLoading || admin.usersPage >= admin.usersTotalPages"
          aria-label="下一页"
          @click="admin.changeUsersPage(admin.usersPage + 1)"
        >
          下一页
        </RayButton>
      </div>
    </div>

    <!-- 禁用确认弹窗 -->
    <ConfirmDialog
      :open="!!pending"
      :title="selfBlocked ? '无法禁用当前账号' : '禁用用户'"
      :message="
        selfBlocked
          ? '这是你当前登录的管理员账号。禁用后你将无法登录，请改用另一个管理员账号操作。'
          : `确定禁用用户「${pending?.username || pending?.id}」吗？禁用后将立即吊销其登录令牌，无法继续登录与提问。`
      "
      :confirm-text="selfBlocked ? '知道了' : '确认禁用'"
      :cancel-text="selfBlocked ? '关闭' : '取消'"
      :tone="selfBlocked ? 'default' : 'danger'"
      :loading="admin.statusBusy"
      @confirm="confirmToggle"
      @cancel="closeDialog"
    />

    <!-- 重置用户密码弹窗 -->
    <Teleport to="body">
      <div
        v-if="resetTarget"
        class="modal-backdrop"
        role="dialog"
        aria-modal="true"
        aria-labelledby="reset-pwd-title"
        @click.self="closeResetDialog"
      >
        <form class="modal-card" @submit.prevent="submitResetPassword">
          <h3 id="reset-pwd-title" class="modal-title">
            重置用户「{{ resetTarget.username || `#${resetTarget.id}` }}」的密码
          </h3>
          <p class="modal-desc">
            设置新密码后，该用户所有已登录设备的 Token 会立即失效，同时自动解除登录失败锁定状态。
          </p>

          <label class="field">
            <span class="field-label">新密码（{{ PASSWORD_MIN }}~{{ PASSWORD_MAX }} 位，须含字母与数字）</span>
            <div class="pwd-row">
              <input
                v-model="newPassword"
                class="control"
                type="text"
                autocomplete="off"
                placeholder="输入新密码或点击右侧随机生成"
              />
              <RayButton size="sm" @click="generateRandomPassword">随机生成</RayButton>
              <RayButton v-if="newPassword" size="sm" @click="copyPassword">复制</RayButton>
            </div>
            <span v-if="resetError" class="field-error" role="alert">{{ resetError }}</span>
          </label>

          <div class="modal-actions">
            <RayButton size="sm" :disabled="admin.userActionBusy" @click="closeResetDialog">取消</RayButton>
            <RayButton type="submit" variant="primary" size="sm" :loading="admin.userActionBusy">
              确认重置密码
            </RayButton>
          </div>
        </form>
      </div>
    </Teleport>
  </section>
</template>

<style scoped>
.panel-body {
  display: grid;
  gap: 12px;
  align-content: start;
}

.toolbar {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-end;
  gap: 10px;
}

.field {
  display: grid;
  gap: 5px;
  min-width: 0;
}

.field-label {
  font-size: 11px;
  color: var(--text-dim);
}

.control {
  height: 34px;
  min-width: 200px;
  padding: 0 10px;
  border: 1px solid var(--border-2);
  border-radius: var(--radius-md);
  background: var(--input-bg);
  color: var(--text);
  font-size: 13px;
  transition: border-color var(--fast), box-shadow var(--fast);
}

.control:focus-visible {
  border-color: var(--accent);
  box-shadow: var(--focus-ring);
}

.toolbar-actions {
  display: flex;
  gap: 8px;
}

.table-scroll {
  overflow-x: auto;
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  background: var(--input-bg);
  overscroll-behavior-x: contain;
}

.data-table {
  width: 100%;
  min-width: 860px;
  border-collapse: collapse;
  font-size: 13px;
}

.data-table th,
.data-table td {
  padding: 9px 12px;
  text-align: left;
  border-bottom: 1px solid var(--border);
}

.data-table thead th {
  position: sticky;
  top: 0;
  z-index: var(--z-sticky);
  background: var(--bg-3);
  font-size: 12px;
  font-weight: 600;
  color: var(--text-muted);
  white-space: nowrap;
}

.data-table tbody tr:last-child td {
  border-bottom: none;
}

.data-table tbody tr:hover td {
  background: var(--hover);
}

.row-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.mono {
  font-family: var(--mono);
  color: var(--text-dim);
}

.nowrap {
  white-space: nowrap;
}

.state {
  padding: 22px 12px;
  text-align: center;
  color: var(--text-dim);
  font-size: 13px;
}

.state.error {
  padding: 10px 12px;
  text-align: left;
  border-radius: var(--radius-md);
  color: var(--danger);
  background: color-mix(in srgb, var(--danger) 10%, transparent);
}

.pager {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}

.pager-info {
  font-size: 12px;
  color: var(--text-muted);
}

.pager-actions {
  display: flex;
  gap: 8px;
}

/* ── 重置密码弹窗 ── */
.modal-backdrop {
  position: fixed;
  inset: 0;
  z-index: var(--z-modal, 1000);
  display: grid;
  place-items: center;
  padding: 16px;
  background: rgb(0 0 0 / 45%);
}

.modal-card {
  width: min(460px, 100%);
  padding: 18px;
  border-radius: var(--radius-lg);
  border: 1px solid var(--border);
  background: var(--panel-bg);
  box-shadow: var(--shadow-lv2);
  display: grid;
  gap: 12px;
}

.modal-title {
  font-size: 15px;
  font-weight: 700;
}

.modal-desc {
  font-size: 12px;
  color: var(--text-muted);
  line-height: 1.6;
}

.pwd-row {
  display: flex;
  gap: 6px;
}

.pwd-row .control {
  flex: 1;
  min-width: 0;
  font-family: var(--mono);
}

.field-error {
  font-size: 12px;
  color: var(--danger);
}

.modal-actions {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
  margin-top: 4px;
}

@media (max-width: 560px) {
  .control {
    min-width: 0;
    width: 100%;
  }

  .field {
    flex: 1 1 160px;
  }
}
</style>
