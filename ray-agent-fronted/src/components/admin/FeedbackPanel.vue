<script setup>
import { ref, watch } from 'vue'
import AdminStatusBadge from '@/components/admin/AdminStatusBadge.vue'
import RayButton from '@/components/ui/RayButton.vue'
import { useAdminStore } from '@/stores/admin'
import { fmtTime } from '@/utils/format'

const admin = useAdminStore()

const typeFilter = ref(admin.feedbacksType)
const statusFilter = ref(admin.feedbacksStatus)
const replyingId = ref(null)
const replyDraft = ref('')

watch(
  () => [admin.feedbacksType, admin.feedbacksStatus],
  ([nextType, nextStatus]) => {
    typeFilter.value = nextType
    statusFilter.value = nextStatus
  },
)

function onSearch() {
  admin.searchFeedbacks({ type: typeFilter.value, status: statusFilter.value })
}

function onReset() {
  typeFilter.value = ''
  statusFilter.value = ''
  admin.searchFeedbacks({ type: '', status: '' })
}

function toggleStatus(item) {
  const next = String(item.status || '').toUpperCase() === 'DONE' ? 'NEW' : 'DONE'
  admin.changeFeedbackStatus(item.id, next)
}

function startReply(item) {
  if (String(replyingId.value) === String(item.id)) {
    replyingId.value = null
    replyDraft.value = ''
    return
  }
  replyingId.value = item.id
  replyDraft.value = item.adminReply || ''
}

async function saveReply(item, markDone = true) {
  const status = markDone ? 'DONE' : (String(item.status || 'NEW').toUpperCase() === 'DONE' ? 'DONE' : 'NEW')
  const ok = await admin.changeFeedbackStatus(item.id, status, replyDraft.value)
  if (ok) {
    replyingId.value = null
    replyDraft.value = ''
  }
}
</script>

<template>
  <section class="panel-body" aria-label="用户反馈">
    <form class="toolbar" role="search" @submit.prevent="onSearch">
      <label class="field">
        <span class="field-label">反馈类型</span>
        <select v-model="typeFilter" class="control" aria-label="按反馈类型筛选">
          <option value="">全部类型</option>
          <option value="SUGGESTION">功能建议</option>
          <option value="BUG">缺陷反馈</option>
        </select>
      </label>

      <label class="field">
        <span class="field-label">处理状态</span>
        <select v-model="statusFilter" class="control" aria-label="按处理状态筛选">
          <option value="">全部状态</option>
          <option value="NEW">待处理</option>
          <option value="DONE">已处理</option>
        </select>
      </label>

      <div class="toolbar-actions">
        <RayButton type="submit" variant="primary" size="sm" :loading="admin.feedbacksLoading">筛选</RayButton>
        <RayButton size="sm" @click="onReset">重置</RayButton>
      </div>
    </form>

    <p v-if="admin.feedbacksError" class="state error" role="alert">{{ admin.feedbacksError }}</p>

    <div class="table-scroll">
      <table class="data-table">
        <caption class="sr-only">用户提交的功能建议与缺陷反馈列表</caption>
        <thead>
          <tr>
            <th scope="col">ID</th>
            <th scope="col">提交用户</th>
            <th scope="col">类型</th>
            <th scope="col">反馈内容</th>
            <th scope="col">状态</th>
            <th scope="col">提交时间</th>
            <th scope="col">操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-if="admin.feedbacksLoading">
            <td colspan="7" class="state">加载中…</td>
          </tr>
          <tr v-else-if="!admin.feedbacks.length">
            <td colspan="7" class="state">暂无用户反馈记录</td>
          </tr>
          <template v-else>
            <tr v-for="item in admin.feedbacks" :key="item.id">
              <td class="mono">{{ item.id }}</td>
              <td class="nowrap">
                <strong>{{ item.username || `用户#${item.userId}` }}</strong>
                <span v-if="item.email" class="sub-email">{{ item.email }}</span>
              </td>
              <td><AdminStatusBadge :value="item.type || 'SUGGESTION'" /></td>
              <td class="content-cell">
                <p class="fb-body">{{ item.content || '—' }}</p>
                <div v-if="item.adminReply" class="reply-box">
                  <span class="reply-label">管理员答复：</span>
                  <span>{{ item.adminReply }}</span>
                  <span v-if="item.repliedAt" class="reply-time">（{{ fmtTime(item.repliedAt) }}）</span>
                </div>
                <div v-if="String(replyingId) === String(item.id)" class="reply-editor">
                  <textarea
                    v-model="replyDraft"
                    class="reply-textarea"
                    rows="2"
                    maxlength="1000"
                    placeholder="填写处理说明或回复内容（留空则清空原回复）"
                  ></textarea>
                  <div class="reply-actions">
                    <RayButton size="sm" variant="primary" :loading="admin.feedbackStatusBusy" @click="saveReply(item, true)">
                      保存回复并标记已处理
                    </RayButton>
                    <RayButton size="sm" :disabled="admin.feedbackStatusBusy" @click="saveReply(item, false)">
                      仅保存备注
                    </RayButton>
                    <RayButton size="sm" variant="ghost" :disabled="admin.feedbackStatusBusy" @click="replyingId = null">
                      取消
                    </RayButton>
                  </div>
                </div>
              </td>
              <td><AdminStatusBadge :value="item.status || 'NEW'" /></td>
              <td class="nowrap">{{ fmtTime(item.createdAt) }}</td>
              <td class="nowrap">
                <div class="row-actions">
                  <RayButton
                    size="sm"
                    :disabled="admin.feedbackStatusBusy"
                    @click="startReply(item)"
                  >
                    {{ String(replyingId) === String(item.id) ? '收起' : (item.adminReply ? '修改回复' : '回复') }}
                  </RayButton>
                  <RayButton
                    size="sm"
                    :variant="String(item.status).toUpperCase() === 'DONE' ? 'default' : 'brand'"
                    :disabled="admin.feedbackStatusBusy"
                    @click="toggleStatus(item)"
                  >
                    {{ String(item.status).toUpperCase() === 'DONE' ? '重新打开' : '标记已处理' }}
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
        第 {{ admin.feedbacksPage }} / {{ admin.feedbacksTotalPages }} 页 · 共 {{ admin.feedbacksTotal }} 条
      </span>
      <div class="pager-actions">
        <RayButton
          size="sm"
          :disabled="admin.feedbacksLoading || admin.feedbacksPage <= 1"
          @click="admin.changeFeedbacksPage(admin.feedbacksPage - 1)"
        >
          上一页
        </RayButton>
        <RayButton
          size="sm"
          :disabled="admin.feedbacksLoading || admin.feedbacksPage >= admin.feedbacksTotalPages"
          @click="admin.changeFeedbacksPage(admin.feedbacksPage + 1)"
        >
          下一页
        </RayButton>
      </div>
    </div>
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
  min-width: 160px;
  padding: 0 10px;
  border: 1px solid var(--border-2);
  border-radius: var(--radius-md);
  background: var(--input-bg);
  color: var(--text);
  font-size: 13px;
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
  min-width: 740px;
  border-collapse: collapse;
  font-size: 13px;
}

.data-table th,
.data-table td {
  padding: 9px 12px;
  text-align: left;
  border-bottom: 1px solid var(--border);
  vertical-align: top;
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

.mono {
  font-family: var(--mono);
  color: var(--text-dim);
}

.nowrap {
  white-space: nowrap;
}

.sub-email {
  display: block;
  font-size: 11px;
  color: var(--text-dim);
}

.content-cell {
  max-width: 460px;
  line-height: 1.6;
  white-space: pre-wrap;
  word-break: break-word;
}

.fb-body {
  margin: 0;
}

.reply-box {
  margin-top: 6px;
  padding: 6px 8px;
  border-left: 2px solid var(--accent);
  border-radius: 0 var(--radius-sm) var(--radius-sm) 0;
  background: color-mix(in srgb, var(--accent) 8%, transparent);
  font-size: 12px;
  line-height: 1.5;
}

.reply-label {
  font-weight: 600;
  color: var(--accent);
}

.reply-time {
  color: var(--text-dim);
  font-size: 11px;
}

.reply-editor {
  margin-top: 8px;
  display: grid;
  gap: 6px;
}

.reply-textarea {
  width: 100%;
  padding: 7px 9px;
  border: 1px solid var(--border-2);
  border-radius: var(--radius-sm);
  background: var(--bg);
  color: var(--text);
  font-size: 12.5px;
  line-height: 1.5;
  resize: vertical;
  font-family: inherit;
}

.reply-actions,
.row-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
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
</style>
