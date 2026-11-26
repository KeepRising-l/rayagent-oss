<script setup>
import { computed, reactive, watch } from 'vue'
import AdminStatusBadge from '@/components/admin/AdminStatusBadge.vue'
import RayButton from '@/components/ui/RayButton.vue'
import RayIcon from '@/components/ui/RayIcon.vue'
import { useAdminStore } from '@/stores/admin'
import { useLlmStore } from '@/stores/llm'

const admin = useAdminStore()
const llmStore = useLlmStore()

const embeddingForm = reactive({
  url: '',
  model: '',
  apiKey: '',
})

const searchForm = reactive({
  url: '',
  maxResults: 5,
  apiKey: '',
})

const llmForm = reactive({
  baseUrl: '',
  model: '',
  apiKey: '',
})

watch(
  () => admin.configServices,
  (services) => {
    if (!services) return
    if (services.embedding) {
      embeddingForm.url = services.embedding.url || ''
      embeddingForm.model = services.embedding.model || ''
      embeddingForm.apiKey = ''
    }
    if (services.search) {
      searchForm.url = services.search.url || ''
      searchForm.maxResults = Number(services.search.maxResults) || 5
      searchForm.apiKey = ''
    }
    if (services.llm) {
      llmForm.baseUrl = services.llm.baseUrl || ''
      llmForm.model = services.llm.model || ''
      llmForm.apiKey = ''
    }
  },
  { immediate: true },
)

const services = computed(() => admin.configServices || {})
const embeddingMeta = computed(() => services.value.embedding || {})
const searchMeta = computed(() => services.value.search || {})
const llmMeta = computed(() => services.value.llm || {})
const kbSummary = computed(() => admin.ingestionSummary || { ready: 0, processing: 0, pending: 0, failed: 0, total: 0 })

async function saveEmbedding() {
  const ok = await admin.saveServiceConfig('embedding', {
    url: embeddingForm.url.trim(),
    model: embeddingForm.model.trim(),
    apiKey: embeddingForm.apiKey.trim(),
  })
  if (ok) embeddingForm.apiKey = ''
}

async function resetEmbedding() {
  await admin.saveServiceConfig('embedding', { reset: true })
}

async function saveSearch() {
  const ok = await admin.saveServiceConfig('search', {
    url: searchForm.url.trim(),
    maxResults: Number(searchForm.maxResults) || 5,
    apiKey: searchForm.apiKey.trim(),
  })
  if (ok) searchForm.apiKey = ''
}

async function resetSearch() {
  await admin.saveServiceConfig('search', { reset: true })
}

async function saveLlm() {
  const ok = await admin.saveServiceConfig('llm', {
    baseUrl: llmForm.baseUrl.trim(),
    model: llmForm.model.trim(),
    apiKey: llmForm.apiKey.trim(),
  })
  if (ok) {
    llmForm.apiKey = ''
    await llmStore.refresh()
  }
}

async function testLlm() {
  await admin.testService('llm', {
    baseUrl: llmForm.baseUrl.trim(),
    model: llmForm.model.trim(),
    apiKey: llmForm.apiKey.trim(),
  })
}

async function fetchLlmModels() {
  const models = await admin.fetchLlmModels({
    baseUrl: llmForm.baseUrl.trim(),
    apiKey: llmForm.apiKey.trim(),
  })
  if (models.length && !llmForm.model.trim()) {
    llmForm.model = models[0]
  }
}

async function resetLlm() {
  const ok = await admin.saveServiceConfig('llm', { reset: true })
  if (ok) {
    admin.llmModels = []
    await llmStore.refresh()
  }
}
</script>

<template>
  <section class="panel-body" aria-label="工具与服务配置">
    <div class="toolbar">
      <div class="toolbar-intro">
        <h3 class="section-title">系统级模型与工具服务密钥（热更新）</h3>
        <p class="section-desc">
          在此替换向量化（Embedding）、联网搜索（Tavily）及平台默认对话模型的 API Key 与服务地址，保存后无需重启后端立即生效。敏感密钥经 AES-256-GCM 加密存储。
        </p>
      </div>
      <RayButton size="sm" :loading="admin.configLoading" @click="admin.loadConfig()">
        <RayIcon name="refresh" :size="14" /> 刷新配置
      </RayButton>
    </div>

    <p v-if="admin.configError" class="state error" role="alert">{{ admin.configError }}</p>

    <div v-if="admin.configLoading && !admin.configServices" class="state">正在加载服务与工具配置…</div>

    <template v-else>
      <div class="service-grid">
        <!-- 1. 向量大模型服务 (Embedding) -->
        <form class="service-card" @submit.prevent="saveEmbedding">
          <div class="card-head">
            <div>
              <h4 class="card-title">向量大模型服务 (Embedding)</h4>
              <p class="card-sub">用于知识库文档切片入库与混合检索</p>
            </div>
            <AdminStatusBadge :value="embeddingMeta.source || 'UNCONFIGURED'" />
          </div>

          <div class="key-status">
            <span class="key-label">当前生效 Key：</span>
            <code class="key-mask">{{ embeddingMeta.apiKeyMasked || '未配置（需设置密钥或本地 Ollama）' }}</code>
          </div>

          <label class="field">
            <span class="field-label">接口地址 (embedding.api.url)</span>
            <input
              v-model="embeddingForm.url"
              class="control"
              type="url"
              placeholder="https://api.siliconflow.cn/v1/embeddings"
            />
          </label>

          <label class="field">
            <span class="field-label">向量模型名称 (embedding.model，固定 1024 维)</span>
            <input
              v-model="embeddingForm.model"
              class="control"
              type="text"
              placeholder="BAAI/bge-m3"
            />
          </label>

          <label class="field">
            <span class="field-label">替换 API Key（留空则保持原密钥不变）</span>
            <input
              v-model="embeddingForm.apiKey"
              class="control"
              type="password"
              autocomplete="new-password"
              placeholder="输入新的硅基流动或兼容 Embedding API Key"
            />
          </label>

          <p
            v-if="admin.serviceTestResult.embedding"
            class="test-banner"
            :class="admin.serviceTestResult.embedding.ok ? 'ok' : (admin.serviceTestResult.embedding.fallbackActive ? 'warn' : 'bad')"
          >
            {{ admin.serviceTestResult.embedding.message }}
          </p>

          <div class="card-actions">
            <RayButton
              type="submit"
              variant="primary"
              size="sm"
              :loading="admin.savingService === 'embedding'"
            >
              保存并热生效
            </RayButton>
            <RayButton
              size="sm"
              :loading="admin.testingService === 'embedding'"
              @click="admin.testService('embedding')"
            >
              测试连接
            </RayButton>
            <RayButton
              v-if="embeddingMeta.source === 'OVERRIDE'"
              size="sm"
              :disabled="admin.savingService === 'embedding'"
              @click="resetEmbedding"
            >
              恢复默认
            </RayButton>
          </div>

          <!-- 知识库入库队列联动运维栏 -->
          <div class="kb-ops">
            <div class="kb-ops-stats">
              <span class="kb-ops-title">全站知识库入库状态：</span>
              <span class="kb-pill ok">就绪 {{ kbSummary.ready || 0 }}</span>
              <span class="kb-pill">排队/处理中 {{ (kbSummary.pending || 0) + (kbSummary.processing || 0) }}</span>
              <span class="kb-pill" :class="{ bad: (kbSummary.failed || 0) > 0 }">
                失败 {{ kbSummary.failed || 0 }}
              </span>
            </div>
            <RayButton
              size="sm"
              :variant="(kbSummary.failed || 0) > 0 ? 'brand' : 'default'"
              :loading="admin.retryingKb"
              :disabled="!(kbSummary.failed > 0)"
              @click="admin.retryFailedKb()"
            >
              一键重试失败入库 ({{ kbSummary.failed || 0 }})
            </RayButton>
          </div>
        </form>

        <!-- 2. 联网搜索服务 (Tavily Search) -->
        <form class="service-card" @submit.prevent="saveSearch">
          <div class="card-head">
            <div>
              <h4 class="card-title">联网搜索服务 (Tavily Search)</h4>
              <p class="card-sub">用于智能问答模式的实时网页检索与图片搜集</p>
            </div>
            <AdminStatusBadge :value="searchMeta.source || 'UNCONFIGURED'" />
          </div>

          <div class="key-status">
            <span class="key-label">当前生效 Key：</span>
            <code class="key-mask">{{ searchMeta.apiKeyMasked || '未配置（web_search 将返回暂不可用）' }}</code>
          </div>

          <label class="field">
            <span class="field-label">接口地址 (search.tavily.url)</span>
            <input
              v-model="searchForm.url"
              class="control"
              type="url"
              placeholder="https://api.tavily.com/search"
            />
          </label>

          <label class="field">
            <span class="field-label">默认召回条数 (1 ~ 10)</span>
            <input
              v-model.number="searchForm.maxResults"
              class="control"
              type="number"
              min="1"
              max="10"
            />
          </label>

          <label class="field">
            <span class="field-label">替换 Tavily API Key（留空则保持原密钥不变）</span>
            <input
              v-model="searchForm.apiKey"
              class="control"
              type="password"
              autocomplete="new-password"
              placeholder="输入新的 tvly-... 密钥"
            />
          </label>

          <p
            v-if="admin.serviceTestResult.search"
            class="test-banner"
            :class="admin.serviceTestResult.search.ok ? 'ok' : 'bad'"
          >
            {{ admin.serviceTestResult.search.message }}
          </p>

          <div class="card-actions">
            <RayButton
              type="submit"
              variant="primary"
              size="sm"
              :loading="admin.savingService === 'search'"
            >
              保存并热生效
            </RayButton>
            <RayButton
              size="sm"
              :loading="admin.testingService === 'search'"
              @click="admin.testService('search')"
            >
              测试连接
            </RayButton>
            <RayButton
              v-if="searchMeta.source === 'OVERRIDE'"
              size="sm"
              :disabled="admin.savingService === 'search'"
              @click="resetSearch"
            >
              恢复默认
            </RayButton>
          </div>
        </form>

        <!-- 4. 平台默认对话模型 (Default Chat LLM) -->
        <form class="service-card" @submit.prevent="saveLlm">
          <div class="card-head">
            <div>
              <h4 class="card-title">平台默认对话模型 (Default Chat LLM)</h4>
              <p class="card-sub">
                为用户未配置个人 BYOK 时的兜底对话模型；用户填写个人 Key 后仍以个人配置优先
              </p>
            </div>
            <AdminStatusBadge :value="llmMeta.source || 'UNCONFIGURED'" />
          </div>

          <div class="key-status">
            <span class="key-label">当前生效 Key：</span>
            <code class="key-mask">{{ llmMeta.apiKeyMasked || '未配置（仅使用用户个人 BYOK）' }}</code>
          </div>

          <label class="field">
            <span class="field-label">Base URL (llm.default.base-url)</span>
            <input
              v-model="llmForm.baseUrl"
              class="control"
              type="url"
              placeholder="https://api.deepseek.com"
            />
          </label>

          <label class="field">
            <span class="field-label">默认模型名称 (llm.default.model)</span>
            <div class="model-input-row">
              <input
                v-model="llmForm.model"
                class="control"
                type="text"
                placeholder="deepseek-chat"
              />
              <RayButton
                type="button"
                size="sm"
                :loading="admin.loadingLlmModels"
                @click="fetchLlmModels"
              >
                拉取模型
              </RayButton>
            </div>
          </label>

          <div v-if="admin.llmModels.length" class="model-pills" role="list" aria-label="可用对话模型">
            <button
              v-for="m in admin.llmModels"
              :key="m"
              type="button"
              class="model-pill"
              :class="{ active: llmForm.model === m }"
              @click="llmForm.model = m"
            >
              {{ m }}
            </button>
          </div>

          <label class="field">
            <span class="field-label">替换 API Key（留空则保持原密钥不变）</span>
            <input
              v-model="llmForm.apiKey"
              class="control"
              type="password"
              autocomplete="new-password"
              placeholder="输入平台默认对话模型 API Key"
            />
          </label>

          <p
            v-if="admin.serviceTestResult.llm"
            class="test-banner"
            :class="admin.serviceTestResult.llm.ok ? 'ok' : 'bad'"
          >
            {{ admin.serviceTestResult.llm.message }}
          </p>

          <div class="card-actions">
            <RayButton
              type="submit"
              variant="primary"
              size="sm"
              :loading="admin.savingService === 'llm'"
            >
              保存并热生效
            </RayButton>
            <RayButton
              type="button"
              size="sm"
              :loading="admin.testingService === 'llm'"
              @click="testLlm"
            >
              测试连接
            </RayButton>
            <RayButton
              v-if="llmMeta.source === 'OVERRIDE'"
              size="sm"
              :disabled="admin.savingService === 'llm'"
              @click="resetLlm"
            >
              清空兜底
            </RayButton>
          </div>
        </form>
      </div>

      <!-- 项目 Agent 工具箱总览与启停 -->
      <div class="tools-section">
        <div class="toolbar-intro">
          <h3 class="section-title">项目 Agent 工具箱管理（Tool Registry）</h3>
          <p class="section-desc">
            查看系统中装配的 ReAct / RAG 工具定义、参数契约与依赖就绪状态，支持在线启用或临时停用指定工具。
          </p>
        </div>

        <div class="tools-list">
          <article v-for="tool in admin.configTools" :key="tool.name" class="tool-card">
            <div class="tool-main">
              <div class="tool-title-row">
                <code class="tool-code">{{ tool.name }}</code>
                <strong class="tool-label">{{ tool.label }}</strong>
                <span class="tool-scene">{{ tool.scene }}</span>
                <AdminStatusBadge :value="tool.enabled ? 'ACTIVE' : 'DISABLED'" />
                <span class="dep-badge" :class="tool.ready ? 'ok' : 'warn'">
                  {{ tool.dependencyLabel }}：{{ tool.ready ? '已就绪' : '缺少密钥' }}
                </span>
              </div>
              <p class="tool-desc">{{ tool.description }}</p>
              <div v-if="tool.parameters?.length" class="tool-params">
                <span class="param-label">参数契约：</span>
                <code v-for="param in tool.parameters" :key="param" class="param-chip">{{ param }}</code>
              </div>
            </div>
            <div class="tool-side">
              <RayButton
                size="sm"
                :variant="tool.enabled ? 'danger' : 'brand'"
                :loading="admin.togglingTool === tool.name"
                @click="admin.toggleTool(tool.name, !tool.enabled)"
              >
                {{ tool.enabled ? '停用工具' : '启用工具' }}
              </RayButton>
            </div>
          </article>
        </div>
      </div>
    </template>
  </section>
</template>

<style scoped>
.panel-body {
  display: grid;
  gap: 18px;
  align-content: start;
}

.toolbar {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
}

.toolbar-intro {
  display: grid;
  gap: 4px;
}

.section-title {
  font-size: 14px;
  font-weight: 700;
  color: var(--text);
}

.section-desc {
  font-size: 12px;
  color: var(--text-muted);
  line-height: 1.6;
}

.service-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(310px, 1fr));
  gap: 14px;
}

.service-card {
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding: 15px;
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  background: var(--input-bg);
}

.card-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 8px;
}

.card-title {
  font-size: 14px;
  font-weight: 700;
}

.card-sub {
  margin-top: 2px;
  font-size: 11px;
  color: var(--text-dim);
}

.key-status {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  padding: 7px 10px;
  border-radius: var(--radius-sm);
  background: var(--bg-3);
  font-size: 12px;
}

.key-label {
  color: var(--text-muted);
}

.key-mask {
  font-family: var(--mono);
  font-size: 12px;
  color: var(--accent);
}

.field {
  display: grid;
  gap: 4px;
}

.field-label {
  font-size: 11px;
  color: var(--text-dim);
}

.control {
  height: 34px;
  width: 100%;
  padding: 0 10px;
  border: 1px solid var(--border-2);
  border-radius: var(--radius-md);
  background: var(--bg-3);
  color: var(--text);
  font-size: 13px;
}

.control:focus-visible {
  border-color: var(--accent);
  box-shadow: var(--focus-ring);
}

.test-banner {
  padding: 7px 10px;
  border-radius: var(--radius-sm);
  font-size: 12px;
  line-height: 1.5;
}

.test-banner.ok {
  color: var(--ok);
  background: color-mix(in srgb, var(--ok) 12%, transparent);
}

.test-banner.bad {
  color: var(--danger);
  background: color-mix(in srgb, var(--danger) 12%, transparent);
}

.test-banner.warn {
  color: #b45309;
  background: color-mix(in srgb, #f59e0b 14%, transparent);
}

.card-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin-top: auto;
  padding-top: 4px;
}

.kb-ops {
  margin-top: 6px;
  padding-top: 10px;
  border-top: 1px dashed var(--border);
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.kb-ops-stats {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  font-size: 11px;
}

.kb-ops-title {
  color: var(--text-muted);
}

.kb-pill {
  padding: 2px 7px;
  border-radius: var(--radius-pill);
  background: var(--bg-3);
  color: var(--text-muted);
}

.kb-pill.ok {
  color: var(--ok);
}

.kb-pill.bad {
  color: var(--danger);
  font-weight: 600;
}

/* ── 工具列表 ── */
.tools-section {
  display: grid;
  gap: 12px;
  padding-top: 6px;
  border-top: 1px solid var(--border);
}

.tools-list {
  display: grid;
  gap: 10px;
}

.tool-card {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 13px 15px;
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  background: var(--input-bg);
}

.tool-main {
  display: grid;
  gap: 6px;
  flex: 1 1 420px;
  min-width: 0;
}

.tool-title-row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.tool-code {
  font-family: var(--mono);
  font-size: 12px;
  font-weight: 700;
  padding: 2px 7px;
  border-radius: var(--radius-sm);
  background: var(--accent-soft);
  color: var(--accent);
}

.tool-label {
  font-size: 13px;
}

.tool-scene {
  font-size: 11px;
  color: var(--text-dim);
  padding: 1px 7px;
  border-radius: var(--radius-pill);
  border: 1px solid var(--border);
}

.dep-badge {
  font-size: 11px;
  padding: 1px 8px;
  border-radius: var(--radius-pill);
}

.dep-badge.ok {
  color: var(--ok);
  background: color-mix(in srgb, var(--ok) 12%, transparent);
}

.dep-badge.warn {
  color: var(--danger);
  background: color-mix(in srgb, var(--danger) 12%, transparent);
}

.tool-desc {
  font-size: 12px;
  color: var(--text-muted);
  line-height: 1.6;
}

.tool-params {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  font-size: 11px;
}

.param-label {
  color: var(--text-dim);
}

.param-chip {
  font-family: var(--mono);
  padding: 2px 6px;
  border-radius: var(--radius-sm);
  background: var(--bg-3);
  color: var(--text-muted);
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

.model-input-row {
  display: flex;
  gap: 8px;
  align-items: center;
}

.model-input-row .control {
  flex: 1;
  min-width: 0;
}

.model-pills {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  max-height: 132px;
  overflow-y: auto;
  padding: 6px;
  border-radius: var(--radius-md);
  background: var(--bg-3);
  border: 1px solid var(--border);
}

.model-pill {
  border: 1px solid var(--border);
  background: var(--bg-1);
  color: var(--text-muted);
  font-family: var(--mono);
  font-size: 11px;
  padding: 3px 8px;
  border-radius: var(--radius-pill);
  cursor: pointer;
  transition: all 0.15s ease;
}

.model-pill:hover {
  border-color: var(--accent);
  color: var(--accent);
}

.model-pill.active {
  background: var(--accent-soft);
  border-color: var(--accent);
  color: var(--accent);
  font-weight: 600;
}
</style>
