<script setup>
import { computed, ref } from 'vue'

import AdminStatusBadge from '@/components/admin/AdminStatusBadge.vue'
import ConfirmDialog from '@/components/admin/ConfirmDialog.vue'
import RayButton from '@/components/ui/RayButton.vue'
import { useAdminStore } from '@/stores/admin'
import { fmtTime } from '@/utils/format'

/**
 * 公告管理面板（支持新建/编辑、发布/下线、删除公告）
 */
const admin = useAdminStore()

const titleError = ref('')
const pendingDelete = ref(null)

const draft = computed(() => admin.announcementDraft)
const isEditing = computed(() => draft.value.id !== null)

function onEdit(item) {
  admin.loadAnnouncementDraft(item)
  titleError.value = ''
}

async function onSave() {
  titleError.value = draft.value.title.trim() ? '' : '标题不能为空'
  if (titleError.value) return
  const ok = await admin.saveAnnouncement(draft.value)
  if (ok) admin.resetAnnouncementDraft()
}

function onReset() {
  admin.resetAnnouncementDraft()
  titleError.value = ''
}

function onTogglePublish(item) {
  const next = String(item.status || '').toUpperCase() === 'PUBLISHED' ? 'DRAFT' : 'PUBLISHED'
  admin.saveAnnouncement({ id: item.id, title: item.title, content: item.content, status: next })
}

function askDelete(item) {
  pendingDelete.value = item
}

async function confirmDelete() {
  if (!pendingDelete.value) return
  const ok = await admin.deleteAnnouncement(pendingDelete.value.id)
  if (ok) pendingDelete.value = null
}

function preview(content) {
  const text = String(content || '')
  return text.length > 40 ? `${text.slice(0, 40)}…` : text
}
</script>

<template>
  <section class="panel-body" aria-label="公告管理">
    <!-- 编辑区 -->
    <form class="editor" @submit.prevent="onSave">
      <div class="editor-head">
        <h3 class="editor-title">{{ isEditing ? `编辑公告 #${draft.id}` : '发布新公告' }}</h3>
        <span v-if="isEditing" class="editing-tip">编辑中，保存后覆盖原公告</span>
      </div>

      <label class="field">
        <span class="field-label">标题</span>
        <input
          v-model="draft.title"
          class="control"
          type="text"
          maxlength="80"
          placeholder="公告标题（必填，最多 80 字）"
          :aria-invalid="titleError ? 'true' : 'false'"
        />
        <span v-if="titleError" class="field-error" role="alert">{{ titleError }}</span>
      </label>

      <label class="field">
        <span class="field-label">正文</span>
        <textarea
          v-model="draft.content"
          class="control textarea"
          rows="4"
          placeholder="公告正文（纯文本，会原样展示给用户）"
        ></textarea>
      </label>

      <div class="editor-foot">
        <label class="field field-inline">
          <span class="field-label">状态</span>
          <select v-model="draft.status" class="control control-sm">
            <option value="PUBLISHED">立即发布</option>
            <option value="DRAFT">存为草稿</option>
          </select>
        </label>

        <div class="editor-actions">
          <RayButton type="submit" variant="primary" size="sm" :loading="admin.savingAnnouncement">
            {{ isEditing ? '保存修改' : '发布公告' }}
          </RayButton>
          <RayButton size="sm" :disabled="admin.savingAnnouncement" @click="onReset">清空</RayButton>
        </div>
      </div>
    </form>

    <h3 class="section-title">公告列表</h3>
    <p v-if="admin.announcementsError" class="state error" role="alert">{{ admin.announcementsError }}</p>

    <div class="table-scroll">
      <table class="data-table">
        <caption class="sr-only">公告列表，最新发布的在前</caption>
        <thead>
          <tr>
            <th scope="col">ID</th>
            <th scope="col">标题</th>
            <th scope="col">内容</th>
            <th scope="col">状态</th>
            <th scope="col">创建时间</th>
            <th scope="col">操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-if="admin.announcementsLoading">
            <td colspan="6" class="state">加载中…</td>
          </tr>
          <tr v-else-if="!admin.announcements.length">
            <td colspan="6" class="state">暂无公告</td>
          </tr>
          <template v-else>
            <tr v-for="item in admin.announcements" :key="item.id">
              <td class="mono">{{ item.id }}</td>
              <td class="cell-title">{{ item.title || '—' }}</td>
              <td class="cell-preview">{{ preview(item.content) || '—' }}</td>
              <td><AdminStatusBadge :value="item.status" /></td>
              <td class="nowrap">{{ fmtTime(item.createdAt) }}</td>
              <td>
                <div class="row-actions">
                  <RayButton size="sm" :aria-label="`编辑公告 ${item.title || item.id}`" @click="onEdit(item)">
                    编辑
                  </RayButton>
                  <RayButton
                    size="sm"
                    :variant="String(item.status).toUpperCase() === 'PUBLISHED' ? 'default' : 'brand'"
                    :aria-label="`${String(item.status).toUpperCase() === 'PUBLISHED' ? '下线' : '发布'}公告 ${item.title || item.id}`"
                    @click="onTogglePublish(item)"
                  >
                    {{ String(item.status).toUpperCase() === 'PUBLISHED' ? '下线' : '发布' }}
                  </RayButton>
                  <RayButton
                    size="sm"
                    variant="danger"
                    :aria-label="`删除公告 ${item.title || item.id}`"
                    @click="askDelete(item)"
                  >
                    删除
                  </RayButton>
                </div>
              </td>
            </tr>
          </template>
        </tbody>
      </table>
    </div>

    <ConfirmDialog
      :open="!!pendingDelete"
      title="删除公告"
      :message="`确定永久删除公告「${pendingDelete?.title || pendingDelete?.id}」吗？删除后不可恢复。`"
      confirm-text="确认删除"
      cancel-text="取消"
      tone="danger"
      :loading="admin.deletingAnnouncement"
      @confirm="confirmDelete"
      @cancel="pendingDelete = null"
    />
  </section>
</template>

<style scoped>
.panel-body {
  display: grid;
  gap: 12px;
  align-content: start;
}

.editor {
  display: grid;
  gap: 10px;
  padding: 14px;
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  background: var(--input-bg);
}

.editor-head {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 10px;
}

.editor-title {
  font-size: 13px;
  font-weight: 650;
}

.editing-tip {
  font-size: 11px;
  color: var(--accent);
  background: var(--accent-soft);
  padding: 2px 8px;
  border-radius: var(--radius-pill);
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
  width: 100%;
  height: 34px;
  padding: 0 10px;
  border: 1px solid var(--border-2);
  border-radius: var(--radius-md);
  background: var(--bg-3);
  color: var(--text);
  font-size: 13px;
  transition: border-color var(--fast), box-shadow var(--fast);
}

.control:focus-visible {
  border-color: var(--accent);
  box-shadow: var(--focus-ring);
}

.control-sm {
  width: auto;
  min-width: 130px;
}

.control[aria-invalid='true'] {
  border-color: var(--danger);
}

.textarea {
  height: auto;
  padding: 9px 10px;
  line-height: 1.7;
  resize: vertical;
  font-family: inherit;
}

.field-error {
  font-size: 12px;
  color: var(--danger);
}

.editor-foot {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-end;
  justify-content: space-between;
  gap: 10px;
}

.field-inline {
  flex: 0 0 auto;
}

.editor-actions {
  display: flex;
  gap: 8px;
}

.section-title {
  font-size: 13px;
  font-weight: 650;
  color: var(--text-muted);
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
  min-width: 720px;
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

.cell-title {
  max-width: 220px;
  font-weight: 600;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.cell-preview {
  max-width: 320px;
  color: var(--text-muted);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.mono {
  font-family: var(--mono);
  color: var(--text-dim);
}

.nowrap {
  white-space: nowrap;
}

.row-actions {
  display: flex;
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

@media (max-width: 560px) {
  .editor-foot {
    align-items: stretch;
  }

  .editor-actions {
    width: 100%;
  }
}
</style>
