<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'

import RayIcon from '@/components/ui/RayIcon.vue'
import { askConfirm } from '@/composables/useConfirm'
import { toast } from '@/composables/useToast'
import { useChatStore } from '@/stores/chat'
import { useInterviewStore } from '@/stores/interview'
import { KB_ACCEPT, KB_MAX_UPLOAD_SIZE, useKbStore } from '@/stores/kb'
import { useUiStore } from '@/stores/ui'
import { formatSize, statusLabel, statusTone } from '@/utils/kb-format'

/**
 * 侧边栏文档面板（窄栏版知识库）
 *
 * 为什么不复用 KnowledgeView：侧边栏只有 ~250px，上传表单、标签管理、分页这些
 * 「页面级」能力在这里放不下；但文档的增删查必须与全局共用一份状态（stores/kb），
 * 否则「引用卡片跳分片」之后侧边栏看到的会是另一份列表。
 * 所以这里搬走的是「上传（含 409 覆盖确认）/ 列表 / 标签筛选 / 删除 / 解析中轮询」，
 * 请求一律走 store，组件里不出现任何 fetch。
 */
const kb = useKbStore()
const ui = useUiStore()
const chat = useChatStore()
const interview = useInterviewStore()
const router = useRouter()

/** 解析中轮询间隔：与 KnowledgeView 一致，后端同步解析，通常几秒内落定 */
const POLL_INTERVAL = 4000
/** 复用 stores/kb 导出的上传限制，避免多处硬编码漂移 */
const MAX_UPLOAD_SIZE = KB_MAX_UPLOAD_SIZE
const ACCEPT = KB_ACCEPT
const ACCEPT_ATTR = ACCEPT.join(',')

const fileInput = ref(null)
const uploading = ref(false)
/** 正在删除的文档 id：期间禁用该行按钮，防止连点删两次 */
const deletingId = ref(null)
/** 列表错误态：刷新失败要留痕，否则空列表会被误读成「没有文档」 */
const loadError = ref('')
/** 选中的标签，空串 = 全部 */
const activeTag = ref('')
/** 文档关键词搜索（按标题 / 文件名 / 标签客户端即时过滤） */
const searchKeyword = ref('')
/** 正在内联编辑元数据的文档 ID 与草稿值 */
const editingDocId = ref(null)
const editingTitleValue = ref('')
const editingTagValue = ref('')
const editingWeightValue = ref(1.0)
const savingTag = ref(false)
const tagInputRef = ref(null)

let pollTimer = null

/* ── 展示辅助 ── */

function docLabel(doc) {
  return doc.title || doc.fileName || '未命名文档'
}

/** 定位中的文档高亮：抽屉里看的是哪篇，列表里也要认得出 */
function isActive(doc) {
  return kb.activeDoc?.id != null && String(kb.activeDoc.id) === String(doc.id)
}

/* ── 标签筛选 ── */

/** 「全部」用空串占位，模板里只需比较一个值 */
const tagOptions = computed(() => {
  const seen = new Set()
  const list = [{ value: '', label: '全部' }]
  for (const item of kb.tags) {
    // 后端标签可能重复出现（别名分组），去重后才能当 v-for key
    if (!item?.tag || seen.has(item.tag)) continue
    seen.add(item.tag)
    list.push({ value: item.tag, label: item.tag })
  }
  return list
})

/**
 * 后端列表接口不支持 tag 参数，筛选只能在已取回的列表内做（KnowledgeView 已有先例）。
 * 按「组」而不是按单个标签：检索作用域本身按组生效，只筛别名会让结果和检索对不上。
 */
const groupTags = computed(() => {
  if (!activeTag.value) return []
  const group = kb.tags.find((item) => item.tag === activeTag.value)?.group || activeTag.value
  return kb.tags.filter((item) => (item.group || item.tag) === group).map((item) => item.tag)
})

const visibleDocs = computed(() => {
  let list = kb.docs
  if (activeTag.value) {
    const names = new Set([...groupTags.value, activeTag.value])
    list = list.filter((doc) => names.has(doc.tag))
  }
  const kw = searchKeyword.value.trim().toLowerCase()
  if (!kw) return list
  return list.filter((doc) => {
    const title = String(doc.title || '').toLowerCase()
    const fileName = String(doc.fileName || '').toLowerCase()
    const tag = String(doc.tag || '').toLowerCase()
    return title.includes(kw) || fileName.includes(kw) || tag.includes(kw)
  })
})

async function startEditTag(doc) {
  editingDocId.value = doc.id
  editingTitleValue.value = doc.title || doc.fileName || ''
  editingTagValue.value = doc.tag || ''
  editingWeightValue.value = Number(doc.docWeight ?? 1.0)
  await nextTick()
  const input = Array.isArray(tagInputRef.value) ? tagInputRef.value[0] : tagInputRef.value
  input?.focus?.()
  input?.select?.()
}

function cancelEditTag() {
  editingDocId.value = null
  editingTitleValue.value = ''
  editingTagValue.value = ''
  editingWeightValue.value = 1.0
}

async function saveDocTag(doc) {
  if (savingTag.value) return
  const nextTitle = editingTitleValue.value.trim()
  const nextTag = editingTagValue.value.trim()
  const nextWeight = Number(editingWeightValue.value || 1.0)
  if (!nextTitle) {
    toast.warning('文档标题不能为空')
    return
  }
  if (!nextTag) {
    toast.warning('标签不能为空')
    return
  }
  savingTag.value = true
  try {
    const ok = await kb.updateDocMeta(doc.id, {
      title: nextTitle,
      tag: nextTag,
      docWeight: nextWeight,
    })
    if (ok) {
      chat.loadScopeTags({ force: true })
      cancelEditTag()
    }
  } finally {
    savingTag.value = false
  }
}

/** 一键针对该文档发起单篇精读提问 */
function askAboutDoc(doc) {
  if (doc.status !== 'READY') return
  chat.reset()
  chat.setMode('kb')
  chat.setScopeTag(`document:${doc.id}`)
  ui.closeSidebarOnMobile()
  router.push({ name: 'kb' })
  toast.info(`已锁定《${docLabel(doc)}》作为当前提问范围`)
}

/** 一键以该文档为素材发起模拟面试 */
async function startDocInterview(doc) {
  if (doc.status !== 'READY' || interview.starting) return
  const result = await interview.start({ documentId: doc.id, documentTitle: docLabel(doc) })
  if (result.conflict) {
    if (!interview.records.length) await interview.loadRecords()
    const ongoing = interview.records.find((item) => item.status === 'IN_PROGRESS')
    if (ongoing?.sessionId) {
      toast.info('你已有一场进行中的面试，已为你打开')
      ui.closeSidebarOnMobile()
      router.push({ name: 'kb', params: { sessionId: String(ongoing.sessionId) } })
    } else {
      toast.error(result.message || '已有一场进行中的面试，请先结束它')
    }
    return
  }
  if (!result.ok) return
  const sessionId = interview.current?.sessionId
  ui.closeSidebarOnMobile()
  if (sessionId != null) {
    router.push({ name: 'kb', params: { sessionId: String(sessionId) } })
  }
}

/* ── 数据加载 ── */

async function refresh() {
  try {
    await kb.loadDocs()
    loadError.value = ''
  } catch (error) {
    // 窄栏里再叠一个 toast 会盖住列表本身，内联错误态 + 重试已经够用
    loadError.value = error?.message || '文档列表加载失败'
  }
}

/* ── 上传 ── */

function pickFile() {
  if (uploading.value) return
  fileInput.value?.click()
}

async function onFileChange(event) {
  const files = Array.from(event.target.files || [])
  // 立刻清空 value：连着选同一个文件也要能再次触发 change
  event.target.value = ''
  if (!files.length) return

  uploading.value = true
  try {
    await kb.uploadFiles(files, { tag: activeTag.value })
    loadError.value = ''
  } finally {
    uploading.value = false
  }
}

/* ── 删除 ── */

async function onDelete(doc) {
  const ok = await askConfirm({
    title: '删除文档',
    message: `确定删除「${docLabel(doc)}」吗？其向量分片将一并清除，之后不会再被检索到。`,
    confirmText: '删除',
    danger: true,
  })
  if (!ok) return

  deletingId.value = doc.id
  try {
    // 成功/失败的 toast 由 store 统一给（remove 已处理），这里只关心按钮禁用
    await kb.remove(doc.id)
  } finally {
    deletingId.value = null
  }
}

/* ── 分片定位 ── */

/**
 * 只写定位意图，不跳路由：分片抽屉由 AppLayout 全局承载，
 * 写进 store 后抽屉自己会开，和「引用卡片跳转」共用同一条加载路径。
 */
function openDoc(doc) {
  ui.closeSidebarOnMobile()
  kb.openChunk(doc.id, null, '')
}

/* ── 解析状态轮询 ── */

function schedulePoll() {
  if (pollTimer) return
  pollTimer = setTimeout(async () => {
    pollTimer = null
    if (kb.parsingCount > 0) {
      // 轮询失败静默：网络抖动时反复弹提示比状态晚几秒更新更烦人
      try {
        await kb.loadDocs()
      } catch {
        /* 静默，下一轮再试 */
      }
    }
    // 只有还存在解析中的文档才继续轮询：旧实现无条件重排，
    // parsingCount 归零时 stopPoll 已来不及（pollTimer 已置 null），导致定时器空转到卸载
    if (kb.parsingCount > 0) schedulePoll()
  }, POLL_INTERVAL)
}

function stopPoll() {
  if (pollTimer) {
    clearTimeout(pollTimer)
    pollTimer = null
  }
}

// 只有真的存在解析中的文档才开轮询，全部就绪后自动停，不做无意义请求
watch(
  () => kb.parsingCount,
  (count) => {
    if (count > 0) schedulePoll()
    else stopPoll()
  },
)

onMounted(() => {
  // docs 是全局共享的：别的入口（引用卡片、面试页）已经拉过就不重复请求
  if (!kb.docs.length) refresh()
  if (!kb.tags.length) kb.loadTags()
  if (kb.parsingCount > 0) schedulePoll()
})

onBeforeUnmount(() => {
  // 定时器留着会继续打后端，也会在组件销毁后写已卸载的响应式状态
  stopPoll()
})
</script>

<template>
  <section class="kb-panel" aria-labelledby="kb-panel-title">
    <header class="panel-head">
      <h2 id="kb-panel-title" class="panel-title">
        <RayIcon name="file-text" :size="14" />
        <span class="panel-title-text">文档</span>
        <span class="panel-count" :title="`当前显示 ${visibleDocs.length} / 共 ${kb.total} 篇`">
          ({{ visibleDocs.length }})
        </span>
      </h2>

      <button
        class="upload-btn"
        type="button"
        :disabled="uploading"
        :aria-busy="uploading ? 'true' : 'false'"
        :aria-label="uploading ? '正在上传文件' : '上传文档到知识库'"
        :title="`支持 ${ACCEPT.join(' / ')}，单个不超过 ${formatSize(MAX_UPLOAD_SIZE)}`"
        @click="pickFile"
      >
        <RayIcon name="plus" :size="14" />
        <span>{{ uploading ? '上传中' : '上传' }}</span>
      </button>

      <input
        ref="fileInput"
        class="hidden-input"
        type="file"
        multiple
        :accept="ACCEPT_ATTR"
        aria-label="选择要上传的文档文件"
        @change="onFileChange"
      />
    </header>

    <div class="doc-search">
      <RayIcon name="search" :size="13" class="search-icon" />
      <input
        v-model="searchKeyword"
        type="search"
        class="search-input"
        placeholder="搜索文档标题或标签…"
        aria-label="搜索知识库文档"
      />
      <button
        v-if="searchKeyword"
        type="button"
        class="search-clear"
        aria-label="清空搜索"
        @click="searchKeyword = ''"
      >
        <RayIcon name="close" :size="12" />
      </button>
    </div>

    <div class="tag-row" role="group" aria-label="按标签筛选文档">
      <button
        v-for="item in tagOptions"
        :key="item.value || '__all__'"
        class="tag-chip"
        type="button"
        :class="{ active: activeTag === item.value }"
        :aria-pressed="activeTag === item.value"
        :aria-label="item.value ? `只看标签 ${item.value} 的文档` : '显示全部文档'"
        @click="activeTag = item.value"
      >
        {{ item.label }}
      </button>
    </div>

    <p v-if="kb.parsingCount" class="parsing" role="status">
      <span class="pulse" aria-hidden="true"></span>
      <span class="parsing-text">{{ kb.parsingCount }} 篇解析中，每 {{ POLL_INTERVAL / 1000 }} 秒自动刷新</span>
    </p>

    <!-- 首屏骨架：只在一条都没有时铺，刷新期间保留旧列表，避免整块闪动 -->
    <div v-if="kb.loading && !kb.docs.length" class="skeleton" role="status" aria-label="文档加载中">
      <span v-for="n in 4" :key="n" class="sk-row" aria-hidden="true"></span>
    </div>

    <!-- 错误态：留一个可重试的出口，而不是只给一句「加载失败」 -->
    <div v-else-if="loadError" class="state error" role="alert">
      <p class="state-title">文档加载失败</p>
      <p class="state-desc">{{ loadError }}</p>
      <button class="retry" type="button" @click="refresh">重试</button>
    </div>

    <!-- 空态：区分「一条都没有」和「被标签/搜索筛掉了」 -->
    <div v-else-if="!visibleDocs.length" class="state">
      <RayIcon class="state-icon" name="file-text" :size="26" />
      <p class="state-title">{{ searchKeyword || activeTag ? '没有匹配的文档' : '知识库还是空的' }}</p>
      <p class="state-desc">
        {{ searchKeyword || activeTag ? '可清空搜索词或切到「全部」查看所有文档。' : '上传 PDF / DOCX / TXT / Markdown，解析完成后即可被检索。' }}
      </p>
    </div>

    <ul v-else class="doc-list" :aria-busy="kb.loading ? 'true' : 'false'">
      <li v-for="doc in visibleDocs" :key="doc.id" class="doc-item" :class="{ 'is-active': isActive(doc) }">
        <div class="doc-row">
          <button
            class="doc-open"
            type="button"
            :aria-current="isActive(doc) ? 'true' : undefined"
            :aria-label="`查看《${docLabel(doc)}》的分片，状态${statusLabel(doc.status)}，${doc.chunkCount ?? 0} 个分片`"
            @click="openDoc(doc)"
          >
            <span class="doc-title" :title="doc.fileName || docLabel(doc)">{{ docLabel(doc) }}</span>
            <span class="doc-meta">
              <span class="badge" :class="statusTone(doc.taskStatus || (doc.processing ? 'PARSING' : doc.status))">
                {{ statusLabel(doc.taskStatus || (doc.processing ? 'PARSING' : doc.status)) }}
              </span>
              <span v-if="doc.tag" class="doc-tag-pill" :title="`标签：${doc.tag}`">#{{ doc.tag }}</span>
              <span v-if="Number(doc.docWeight || 1) > 1" class="doc-weight-pill" :title="`检索优先权重：${doc.docWeight}x`">
                ★{{ doc.docWeight }}x
              </span>
              <span class="chunks">{{ doc.chunkCount ?? 0 }} 分片</span>
              <span v-if="doc.taskStatus === 'FAILED' && doc.status === 'READY'" class="chunks">旧版可用</span>
            </span>
            <span v-if="doc.errorMessage" class="doc-error" :title="doc.errorMessage">
              {{ doc.errorMessage }}
            </span>
          </button>

          <div class="doc-actions">
            <button
              v-if="doc.status === 'READY'"
              class="doc-act"
              type="button"
              title="针对该文档提问"
              :aria-label="`针对《${docLabel(doc)}》提问`"
              @click.stop="askAboutDoc(doc)"
            >
              提问
            </button>
            <button
              v-if="doc.status === 'READY'"
              class="doc-act"
              type="button"
              title="以该文档发起模拟面试"
              :aria-label="`以《${docLabel(doc)}》发起模拟面试`"
              @click.stop="startDocInterview(doc)"
            >
              面试
            </button>
            <button
              class="doc-icon-btn"
              type="button"
              :title="doc.tag ? `修改标签（当前：${doc.tag}）` : '设置标签'"
              :aria-label="`修改《${docLabel(doc)}》的标签`"
              @click.stop="startEditTag(doc)"
            >
              <RayIcon name="tag" :size="12" />
            </button>
            <button v-if="(doc.taskId && doc.taskStatus === 'FAILED') || doc.status === 'FAILED'" class="retry" type="button"
              :disabled="kb.retryingTaskId === (doc.taskId || doc.id)" @click="kb.retryTask(doc.taskId, doc.id)">
              {{ kb.retryingTaskId === (doc.taskId || doc.id) ? '提交中' : '重试' }}
            </button>
            <button
              class="doc-del"
              type="button"
              :disabled="deletingId === doc.id"
              :aria-label="`删除《${docLabel(doc)}》`"
              title="删除"
              @click="onDelete(doc)"
            >
              <RayIcon name="close" :size="14" />
            </button>
          </div>
        </div>

        <form v-if="editingDocId === doc.id" class="tag-editor" @submit.prevent="saveDocTag(doc)">
          <input
            v-model="editingTitleValue"
            type="text"
            class="tag-edit-input"
            maxlength="200"
            placeholder="文档标题"
            aria-label="文档标题"
            @keydown.esc.stop.prevent="cancelEditTag"
          />
          <div class="tag-editor-row">
            <input
              ref="tagInputRef"
              v-model="editingTagValue"
              type="text"
              class="tag-edit-input"
              maxlength="50"
              placeholder="标签（最多 50 字）"
              aria-label="文档新标签"
              @keydown.esc.stop.prevent="cancelEditTag"
            />
            <select v-model.number="editingWeightValue" class="tag-edit-select" aria-label="文档重要度权重" title="检索重排序权重">
              <option :value="1.0">普通 1.0x</option>
              <option :value="1.5">重要 1.5x</option>
              <option :value="2.0">核心 2.0x</option>
            </select>
          </div>
          <div class="tag-editor-actions">
            <button type="submit" class="tag-edit-btn primary" :disabled="savingTag">保存</button>
            <button type="button" class="tag-edit-btn" @click="cancelEditTag">取消</button>
          </div>
        </form>
      </li>
    </ul>
  </section>
</template>

<style scoped>
.kb-panel {
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
  height: 100%;
  min-height: 0;
  /* 窄栏硬约束：任何一行都不许把 250px 撑破 */
  max-width: 100%;
  overflow: hidden;
}

/* ── 顶部标题 + 上传 ── */
.panel-head {
  flex: none;
  display: flex;
  align-items: center;
  gap: var(--space-2);
}

.panel-title {
  flex: 1;
  min-width: 0;
  display: flex;
  align-items: center;
  gap: 5px;
  font-size: 13px;
  font-weight: 650;
  overflow: hidden;
}

.panel-title-text {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.panel-count {
  flex: none;
  font-size: 11px;
  font-weight: 400;
  color: var(--text-dim);
}

.doc-error {
  display: block;
  margin-top: 3px;
  overflow: hidden;
  color: var(--danger);
  font-size: 10px;
  line-height: 1.35;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.upload-btn {
  flex: none;
  display: inline-flex;
  align-items: center;
  gap: 3px;
  height: 24px;
  padding: 0 8px;
  border-radius: var(--radius-pill);
  border: 1px solid color-mix(in srgb, var(--accent) 34%, transparent);
  background: var(--accent-soft);
  color: var(--accent);
  font-size: 11px;
  font-weight: 600;
  white-space: nowrap;
  transition: background var(--fast), color var(--fast), opacity var(--fast);
}

.upload-btn:hover:not(:disabled) {
  background: color-mix(in srgb, var(--accent) 20%, transparent);
}

.upload-btn:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.hidden-input {
  display: none;
}

.doc-search {
  flex: none;
  display: flex;
  align-items: center;
  gap: 6px;
  height: 28px;
  padding: 0 8px;
  border-radius: var(--radius-md);
  border: 1px solid var(--border-2);
  background: var(--input-bg);
}

.doc-search:focus-within {
  border-color: color-mix(in srgb, var(--accent) 45%, transparent);
}

.search-icon {
  color: var(--text-dim);
  flex: none;
}

.search-input {
  flex: 1;
  min-width: 0;
  border: 0;
  background: transparent;
  color: var(--text);
  font-size: 11.5px;
  outline: none;
}

.search-clear {
  flex: none;
  display: inline-grid;
  place-items: center;
  width: 18px;
  height: 18px;
  border-radius: var(--radius-sm);
  color: var(--text-dim);
}

.search-clear:hover {
  color: var(--text);
  background: var(--hover);
}

/* ── 标签筛选 chip ── */
.tag-row {
  flex: none;
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-1);
  /* 标签多时最多占三行，再多就让列表自己滚，别把列表挤没 */
  max-height: 84px;
  overflow-y: auto;
}

.tag-chip {
  max-width: 100%;
  height: 22px;
  padding: 0 9px;
  border-radius: var(--radius-pill);
  border: 1px solid var(--border-2);
  background: var(--input-bg);
  color: var(--text-muted);
  font-size: 11px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  transition: color var(--fast), border-color var(--fast), background var(--fast);
}

.tag-chip:hover {
  color: var(--accent);
  border-color: color-mix(in srgb, var(--accent) 40%, transparent);
}

.tag-chip.active {
  background: var(--accent-soft);
  border-color: color-mix(in srgb, var(--accent) 34%, transparent);
  color: var(--accent);
  font-weight: 600;
}

/* ── 解析中提示 ── */
.parsing {
  flex: none;
  display: flex;
  align-items: center;
  gap: 5px;
  min-width: 0;
  font-size: 11px;
  color: var(--warn);
}

.pulse {
  flex: none;
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: currentColor;
  animation: ray-fade-in 1s infinite alternate;
}

.parsing-text {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* ── 列表 ── */
.doc-list {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  list-style: none;
  display: grid;
  align-content: start;
  gap: 2px;
}

.doc-item {
  display: flex;
  flex-direction: column;
  gap: 4px;
  border-radius: var(--radius-md);
  transition: background var(--fast);
}

.doc-row {
  display: flex;
  align-items: center;
  gap: 2px;
  width: 100%;
  min-width: 0;
}

.doc-tag-pill {
  max-width: 72px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: var(--accent);
  font-weight: 500;
}

.doc-weight-pill {
  color: var(--warn);
  font-weight: 600;
  font-size: 10px;
}

.doc-actions {
  flex: none;
  display: flex;
  align-items: center;
  gap: 2px;
  padding-right: 4px;
}

.doc-act,
.doc-icon-btn {
  flex: none;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  height: 20px;
  padding: 0 5px;
  border-radius: var(--radius-sm);
  color: var(--text-muted);
  font-size: 10px;
  opacity: 0;
  transition: opacity var(--fast), background var(--fast), color var(--fast);
}

.doc-icon-btn {
  width: 20px;
  padding: 0;
}

.doc-item:hover .doc-act,
.doc-item:hover .doc-icon-btn,
.doc-item:focus-within .doc-act,
.doc-item:focus-within .doc-icon-btn {
  opacity: 1;
}

.doc-act:hover,
.doc-icon-btn:hover {
  background: var(--active);
  color: var(--accent);
}

.tag-editor {
  display: flex;
  flex-direction: column;
  gap: 5px;
  padding: 4px 6px 8px 8px;
}

.tag-editor-row,
.tag-editor-actions {
  display: flex;
  align-items: center;
  gap: 4px;
}

.tag-edit-select {
  height: 24px;
  padding: 0 4px;
  border-radius: var(--radius-sm);
  border: 1px solid var(--border-2);
  background: var(--input-bg);
  color: var(--text);
  font-size: 10.5px;
  outline: none;
}

.tag-edit-input {
  flex: 1;
  min-width: 0;
  height: 24px;
  padding: 0 7px;
  border-radius: var(--radius-sm);
  border: 1px solid var(--border-2);
  background: var(--input-bg);
  color: var(--text);
  font-size: 11px;
  outline: none;
}

.tag-edit-input:focus {
  border-color: var(--accent);
}

.tag-edit-btn {
  flex: none;
  height: 24px;
  padding: 0 7px;
  border-radius: var(--radius-sm);
  border: 1px solid var(--border-2);
  background: var(--input-bg);
  color: var(--text-muted);
  font-size: 10.5px;
}

.tag-edit-btn.primary {
  border-color: color-mix(in srgb, var(--accent) 40%, transparent);
  background: var(--accent-soft);
  color: var(--accent);
  font-weight: 600;
}

.doc-item:hover {
  background: var(--hover);
}

/* 正在看分片的那篇：左侧强调条，深色主题下也认得出来 */
.doc-item.is-active {
  background: var(--accent-soft);
  box-shadow: inset 2px 0 0 var(--accent);
}

.doc-open {
  flex: 1;
  min-width: 0;
  display: grid;
  gap: 2px;
  padding: 6px 4px 6px 8px;
  border-radius: var(--radius-md);
  text-align: left;
}

.doc-title {
  font-size: 12px;
  color: var(--text);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.doc-item.is-active .doc-title {
  color: var(--accent);
  font-weight: 600;
}

.doc-meta {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
  font-size: 10px;
  color: var(--text-dim);
}

.chunks {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* 状态徽标：颜色只消费 tokens 的 --ok / --warn / --danger */
.badge {
  flex: none;
  padding: 1px 7px;
  border-radius: var(--radius-pill);
  font-size: 10px;
  font-weight: 600;
  border: 1px solid transparent;
  white-space: nowrap;
}

.badge.ok {
  color: var(--ok);
  background: color-mix(in srgb, var(--ok) 14%, transparent);
  border-color: color-mix(in srgb, var(--ok) 32%, transparent);
}

.badge.warn {
  color: var(--warn);
  background: color-mix(in srgb, var(--warn) 16%, transparent);
  border-color: color-mix(in srgb, var(--warn) 34%, transparent);
}

.badge.danger {
  color: var(--danger);
  background: color-mix(in srgb, var(--danger) 14%, transparent);
  border-color: color-mix(in srgb, var(--danger) 32%, transparent);
}

.badge.pending {
  color: var(--text-muted);
  background: var(--hover);
  border-color: var(--border-2);
}

/* 删除：默认收起避免误点，但始终占位（不遮标题、hover 时也不跳动）；
   键盘 Tab 进来靠 :focus-within 显形，触屏没有 hover 所以常显 */
.doc-del {
  flex: none;
  /* 图标是 block 元素，方形删除按钮用 flex 居中 */
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 20px;
  height: 20px;
  border-radius: var(--radius-sm);
  color: var(--text-dim);
  opacity: 0;
  transition: opacity var(--fast), background var(--fast), color var(--fast);
}

.doc-item:hover .doc-del,
.doc-item:focus-within .doc-del {
  opacity: 1;
}

.doc-del:hover:not(:disabled) {
  background: var(--active);
  color: var(--danger);
}

.doc-del:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

@media (hover: none) {
  .doc-del {
    opacity: 1;
  }
}

/* ── 骨架 / 状态块 ── */
.skeleton {
  flex: 1;
  display: grid;
  align-content: start;
  gap: 6px;
}

.sk-row {
  height: 40px;
  border-radius: var(--radius-md);
  background: var(--hover);
  animation: kb-sk-pulse calc(var(--slow) * 2) var(--ease) infinite alternate;
}

@keyframes kb-sk-pulse {
  from {
    opacity: 0.5;
  }
  to {
    opacity: 1;
  }
}

.state {
  flex: 1;
  display: grid;
  align-content: center;
  justify-items: center;
  gap: 4px;
  padding: var(--space-4) var(--space-2);
  text-align: center;
}

.state-icon {
  opacity: 0.85;
}

.state-title {
  font-size: 12px;
  font-weight: 600;
  overflow-wrap: anywhere;
}

.state-desc {
  font-size: 11px;
  line-height: 1.6;
  color: var(--text-dim);
  overflow-wrap: anywhere;
}

.state.error .state-title {
  color: var(--danger);
}

.retry {
  margin-top: var(--space-2);
  height: 24px;
  padding: 0 10px;
  border-radius: var(--radius-sm);
  border: 1px solid var(--border-2);
  background: var(--input-bg);
  color: var(--text-muted);
  font-size: 11px;
  transition: color var(--fast), border-color var(--fast);
}

.retry:hover {
  color: var(--accent);
  border-color: color-mix(in srgb, var(--accent) 40%, transparent);
}
</style>
