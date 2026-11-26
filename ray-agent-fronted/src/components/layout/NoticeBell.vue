<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'

import RayButton from '@/components/ui/RayButton.vue'
import RayIcon from '@/components/ui/RayIcon.vue'
import { useAuthStore } from '@/stores/auth'
import { useNoticeStore } from '@/stores/notice'
import { fmtTime } from '@/utils/format'

/**
 * 右上角铃铛：公告 + 提交建议
 *
 * 交互约定：
 *  - 有未读公告时铃铛右上角显红点，全部已读即消失（红点只依赖 store.unreadCount）；
 *  - 点铃铛展开浮层卡片，内含「公告 / 提交建议」两个 tab；
 *  - 点卡片外部区域或按 Esc 关闭。
 *
 * 公告自动提醒由 AnnouncementPrompt 负责；铃铛保留列表和反馈入口。
 */
const notice = useNoticeStore()
const auth = useAuthStore()

const open = ref(false)
const wrapRef = ref(null)

/** 提交建议 Tab 的正文 */
const suggesting = ref('')

/** 管理员「新增公告」内联表单（不再跳管理端，符合"在此页面"的要求） */
const creating = ref(false)
const draftTitle = ref('')
const draftContent = ref('')

const items = computed(() => notice.announcements)
const myFeedbacks = computed(() => notice.feedbacks || [])
const isAnnouncementTab = computed(() => notice.activeTab === 'announcement')

function toggle() {
  open.value = !open.value
}

function close() {
  open.value = false
  creating.value = false
}

function switchTab(tab) {
  if (tab === notice.activeTab) return
  notice.setActiveTab(tab)
  creating.value = false
  // 切回公告或反馈时刷新一次，保证管理员发布/回复后能及时看到最新状态
  if (tab === 'announcement') notice.loadAnnouncements()
  else if (tab === 'feedback') notice.loadMyFeedbacks()
}

function startCreate() {
  creating.value = true
  draftTitle.value = ''
  draftContent.value = ''
}

async function onPublish() {
  const ok = await notice.publishAnnouncement({ title: draftTitle.value, content: draftContent.value })
  if (ok) {
    creating.value = false
    draftTitle.value = ''
    draftContent.value = ''
  }
}

async function onSubmitFeedback() {
  const ok = await notice.submitFeedback(suggesting.value)
  if (ok) suggesting.value = ''
}

function onDocumentClick(event) {
  if (!open.value) return
  if (wrapRef.value && !wrapRef.value.contains(event.target)) close()
}

function onKeydown(event) {
  if (event.key === 'Escape') close()
}

onMounted(() => {
  document.addEventListener('click', onDocumentClick)
  document.addEventListener('keydown', onKeydown)
})

onBeforeUnmount(() => {
  document.removeEventListener('click', onDocumentClick)
  document.removeEventListener('keydown', onKeydown)
})

watch(open, (value) => {
  if (!value) return
  if (notice.activeTab === 'feedback') notice.loadMyFeedbacks()
  else notice.loadAnnouncements()
})
</script>

<template>
  <div ref="wrapRef" class="notice-bell">
    <button
      class="bell-btn"
      type="button"
      :aria-expanded="open ? 'true' : 'false'"
      aria-haspopup="dialog"
      :aria-label="notice.hasUnread ? `通知，${notice.unreadCount} 条未读公告` : '通知'"
      @click="toggle"
    >
      <RayIcon name="bell" :size="17" />
      <span v-if="notice.hasUnread" class="bell-dot" aria-hidden="true"></span>
    </button>

    <Transition name="pop">
      <div v-if="open" class="card" role="dialog" aria-label="通知">
        <!-- 两个 Tab -->
        <div class="tabs" role="tablist" aria-label="通知分类">
          <button
            class="tab"
            type="button"
            role="tab"
            :aria-selected="isAnnouncementTab ? 'true' : 'false'"
            :class="{ active: isAnnouncementTab }"
            @click="switchTab('announcement')"
          >
            公告
            <span v-if="notice.hasUnread" class="tab-dot" aria-hidden="true"></span>
          </button>
          <button
            class="tab"
            type="button"
            role="tab"
            :aria-selected="isAnnouncementTab ? 'false' : 'true'"
            :class="{ active: !isAnnouncementTab }"
            @click="switchTab('feedback')"
          >
            提交建议
          </button>
        </div>

        <!-- ── Tab 1：公告 ── -->
        <div v-if="isAnnouncementTab" class="pane" role="tabpanel" aria-label="公告">
          <div v-if="auth.isAdmin" class="pane-head">
            <RayButton v-if="!creating" size="sm" variant="brand" @click="startCreate">
              <RayIcon name="plus" :size="14" /> 新增公告
            </RayButton>
          </div>

          <!-- 管理员内联发布表单 -->
          <form v-if="creating" class="create" @submit.prevent="onPublish">
            <input
              v-model="draftTitle"
              class="control"
              type="text"
              maxlength="80"
              placeholder="公告标题（必填，最多 80 字）"
            />
            <textarea
              v-model="draftContent"
              class="control textarea"
              rows="3"
              placeholder="公告正文（会原样展示给用户）"
            ></textarea>
            <div class="create-actions">
              <RayButton type="submit" size="sm" variant="primary" :loading="notice.publishing">发布</RayButton>
              <RayButton size="sm" :disabled="notice.publishing" @click="creating = false">取消</RayButton>
            </div>
          </form>

          <p v-if="notice.error" class="state error" role="alert">{{ notice.error }}</p>
          <p v-else-if="notice.loading" class="state">加载中…</p>
          <p v-else-if="!items.length" class="state">暂无公告</p>
          <div v-else class="ann-list">
            <!-- 整条可点：点击即标记已读 -->
            <button
              v-for="item in items"
              :key="item.id"
              class="ann"
              type="button"
              :class="{ unread: !item.viewed }"
              :aria-label="`${item.title}${item.viewed ? '（已读）' : '（未读，点击标记已读）'}`"
              @click="notice.markViewed(item.id)"
            >
              <span class="ann-head">
                <span class="ann-title">{{ item.title }}</span>
                <span v-if="!item.viewed" class="ann-badge">未读</span>
              </span>
              <span class="ann-time">{{ fmtTime(item.createdAt) }}</span>
              <span class="ann-body">{{ item.content }}</span>
            </button>
          </div>
        </div>

        <!-- ── Tab 2：提交建议 & 我提交的反馈 ── -->
        <div v-else class="pane" role="tabpanel" aria-label="提交建议">
          <form class="fb-form" @submit.prevent="onSubmitFeedback">
            <textarea
              v-model="suggesting"
              class="control textarea"
              rows="4"
              maxlength="2000"
              placeholder="欢迎写下功能建议或 BUG 反馈，我们会认真阅读…"
              aria-label="建议或反馈内容"
            ></textarea>
            <div class="pane-foot">
              <span class="counter">{{ suggesting.length }} / 2000</span>
              <RayButton
                type="submit"
                size="sm"
                variant="primary"
                :loading="notice.submitting"
                :disabled="!suggesting.trim()"
              >
                提交
              </RayButton>
            </div>
          </form>

          <div class="my-fb-section">
            <div class="my-fb-head">
              <span class="my-fb-title">我的反馈进度</span>
              <button
                type="button"
                class="my-fb-refresh"
                :disabled="notice.feedbacksLoading"
                @click="notice.loadMyFeedbacks()"
              >
                {{ notice.feedbacksLoading ? '刷新中…' : '刷新' }}
              </button>
            </div>
            <p v-if="notice.feedbacksError" class="state error" role="alert">{{ notice.feedbacksError }}</p>
            <p v-else-if="notice.feedbacksLoading && !myFeedbacks.length" class="state small">正在加载我的反馈…</p>
            <p v-else-if="!myFeedbacks.length" class="state small">暂无提交记录</p>
            <ul v-else class="my-fb-list">
              <li v-for="fb in myFeedbacks" :key="fb.id" class="my-fb-item">
                <div class="my-fb-meta">
                  <span class="my-fb-status" :class="String(fb.status).toUpperCase() === 'DONE' ? 'done' : 'pending'">
                    {{ String(fb.status).toUpperCase() === 'DONE' ? '已处理' : '待处理' }}
                  </span>
                  <span class="ann-time">{{ fmtTime(fb.createdAt) }}</span>
                </div>
                <p class="my-fb-content">{{ fb.content }}</p>
                <div v-if="fb.adminReply" class="my-fb-reply">
                  <strong>管理员答复：</strong>{{ fb.adminReply }}
                </div>
              </li>
            </ul>
          </div>
        </div>
      </div>
    </Transition>
  </div>
</template>

<style scoped>
.notice-bell {
  position: relative;
  flex: none;
}

/* 与顶栏其它图标按钮同规格，保证铃铛不显突兀 */
.bell-btn {
  position: relative;
  width: 28px;
  height: 28px;
  display: grid;
  place-items: center;
  border-radius: var(--radius-sm);
  color: var(--text-dim);
  transition: background var(--fast), color var(--fast);
}

.bell-btn:hover {
  background: var(--hover);
  color: var(--text);
}

/* 未读小红点：外圈用页面底色，避免压在铃铛线条上糊成一团 */
.bell-dot {
  position: absolute;
  top: 4px;
  right: 4px;
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--danger);
  box-shadow: 0 0 0 1.5px var(--bg);
}

/* ── 浮层卡片 ── */
.card {
  position: absolute;
  top: calc(100% + 8px);
  right: 0;
  z-index: var(--z-dropdown);
  width: 340px;
  max-width: calc(100vw - 32px);
  padding: 10px;
  display: grid;
  gap: 8px;
  border-radius: var(--radius-lg);
  /* 暖米色玻璃面，与相邻的模式下拉同一套配色；阴影刻意压轻 */
  background: var(--glass-bg-strong);
  border: 1px solid var(--glass-border);
  box-shadow: var(--shadow-lv2);
  -webkit-backdrop-filter: blur(var(--glass-blur)) saturate(var(--glass-saturate));
  backdrop-filter: blur(var(--glass-blur)) saturate(var(--glass-saturate));
}

/* ── Tab ── */
.tabs {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 3px;
  padding: 3px;
  border-radius: var(--radius-md);
  background: var(--hover);
}

.tab {
  position: relative;
  height: 28px;
  border-radius: var(--radius-sm);
  font-size: 12.5px;
  color: var(--text-muted);
  transition: background var(--fast), color var(--fast);
}

.tab:hover {
  color: var(--text);
}

.tab.active {
  background: var(--input-bg);
  color: var(--accent);
  font-weight: 650;
  box-shadow: var(--shadow-lv1);
}

/* Tab 上的未读提示：比铃铛红点更小，避免两个红点抢视觉 */
.tab-dot {
  display: inline-block;
  width: 5px;
  height: 5px;
  margin-left: 5px;
  vertical-align: 1px;
  border-radius: 50%;
  background: var(--danger);
}

/* ── 面板 ── */
.pane {
  display: grid;
  gap: 8px;
  min-width: 0;
}

.pane-head {
  display: flex;
  justify-content: flex-end;
}

/* ── 公告列表 ── */
.ann-list {
  display: grid;
  gap: 2px;
  max-height: 320px;
  overflow-y: auto;
  overscroll-behavior: contain;
}

.ann {
  display: grid;
  gap: 3px;
  width: 100%;
  padding: 9px 10px;
  border-radius: var(--radius-md);
  text-align: left;
  transition: background var(--fast);
}

.ann:hover {
  background: var(--hover);
}

/* 未读：左侧一条焦糖色细线 + 底色，不用整块重色，保持干净 */
.ann.unread {
  background: var(--accent-soft);
  box-shadow: inset 2px 0 0 var(--accent);
}

.ann-head {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
}

.ann-title {
  font-size: 13px;
  font-weight: 600;
  color: var(--text);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.ann-badge {
  flex: none;
  padding: 0 6px;
  border-radius: var(--radius-pill);
  font-size: 10px;
  line-height: 15px;
  color: var(--accent);
  background: color-mix(in srgb, var(--accent) 16%, transparent);
}

.ann-time {
  font-size: 11px;
  color: var(--text-dim);
}

.ann-body {
  font-size: 12.5px;
  line-height: 1.7;
  color: var(--text-muted);
  /* 正文原样展示，保留管理员写的换行 */
  white-space: pre-wrap;
  word-break: break-word;
}

/* ── 表单控件 ── */
.control {
  width: 100%;
  height: 36px;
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

.textarea {
  height: auto;
  padding: 9px 10px;
  line-height: 1.7;
  resize: vertical;
  font-family: inherit;
}

.create {
  display: grid;
  gap: 8px;
  padding: 10px;
  border-radius: var(--radius-md);
  background: var(--input-bg);
  border: 1px solid var(--border);
}

.create-actions {
  display: flex;
  gap: 8px;
}

.pane-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.counter {
  font-size: 11.5px;
  color: var(--text-dim);
}

.state {
  padding: 22px 10px;
  text-align: center;
  font-size: 12.5px;
  color: var(--text-dim);
}

.state.error {
  padding: 10px;
  text-align: left;
  border-radius: var(--radius-md);
  color: var(--danger);
  background: color-mix(in srgb, var(--danger) 10%, transparent);
}

.state.small {
  padding: 12px 6px;
}

.fb-form {
  display: grid;
  gap: 8px;
}

.my-fb-section {
  display: grid;
  gap: 8px;
  padding-top: 8px;
  border-top: 1px dashed var(--border);
}

.my-fb-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.my-fb-title {
  font-size: 12px;
  font-weight: 600;
  color: var(--text-muted);
}

.my-fb-refresh {
  font-size: 11.5px;
  color: var(--accent);
}

.my-fb-list {
  display: grid;
  gap: 8px;
  max-height: 220px;
  overflow-y: auto;
  margin: 0;
  padding: 0;
  list-style: none;
}

.my-fb-item {
  display: grid;
  gap: 5px;
  padding: 9px 10px;
  border-radius: var(--radius-md);
  border: 1px solid var(--border);
  background: var(--input-bg);
}

.my-fb-meta {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.my-fb-status {
  padding: 1px 7px;
  border-radius: var(--radius-pill);
  font-size: 11px;
  font-weight: 600;
}

.my-fb-status.done {
  color: var(--ok);
  background: color-mix(in srgb, var(--ok) 14%, transparent);
}

.my-fb-status.pending {
  color: #b45309;
  background: color-mix(in srgb, #f59e0b 14%, transparent);
}

.my-fb-content {
  margin: 0;
  font-size: 12.5px;
  line-height: 1.55;
  color: var(--text);
  white-space: pre-wrap;
  word-break: break-word;
}

.my-fb-reply {
  padding: 6px 8px;
  border-left: 2px solid var(--accent);
  border-radius: 0 var(--radius-sm) var(--radius-sm) 0;
  background: color-mix(in srgb, var(--accent) 10%, transparent);
  font-size: 12px;
  line-height: 1.5;
  color: var(--text);
}

/* ── 展开动效（与 ModeSwitcher 保持一致） ── */
.pop-enter-active,
.pop-leave-active {
  transition: opacity var(--fast), transform var(--fast);
}

.pop-enter-from,
.pop-leave-to {
  opacity: 0;
  transform: translateY(-6px) scale(0.98);
}

@media (max-width: 560px) {
  .card {
    width: 300px;
  }
}

@media (max-width: 640px) {
  /* 与顶栏其它图标按钮统一到 32px 触控尺寸 */
  .bell-btn {
    width: 32px;
    height: 32px;
  }
}
</style>
