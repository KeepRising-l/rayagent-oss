<script setup>
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'

import RayBrandMark from '@/components/ui/RayBrandMark.vue'
import RayIcon from '@/components/ui/RayIcon.vue'
import { useUiStore } from '@/stores/ui'

const router = useRouter()
const ui = useUiStore()

const SCENES = [
  {
    id: 'multi_hop',
    tab: '多跳知识库',
    badge: 'KNOWLEDGE · AGENTIC RAG',
    badgeTone: 'accent',
    question: '对比一下我笔记里的 Spring 事务传播机制和 MySQL 锁机制',
    answerTitle: '基于私人知识库跨文档对比汇总',
    paragraphs: [
      'Spring 事务默认采用 REQUIRED，需要独立提交审计或隔离失败回滚时使用 REQUIRES_NEW 挂起外层事务；',
      'MySQL InnoDB 在可重复读下通过 Next-Key Lock（Record Lock + Gap Lock）锁定索引记录及间隙，防止幻读。',
    ],
    inlineCites: [1, 2],
    citations: [
      {
        index: 1,
        title: 'Spring 笔记.md',
        meta: '向量 0.91 · 已合并相邻分块 #1-#2',
        excerpt: 'REQUIRED 沿用当前事务；REQUIRES_NEW 会挂起外层事务并新建独立连接提交或回滚。',
      },
      {
        index: 2,
        title: 'MySQL 笔记.md',
        meta: '向量 0.89 · 命中章节分块 #2',
        excerpt: 'InnoDB 行锁包含 Record Lock、Gap Lock 与两者组合而成的 Next-Key Lock。',
      },
    ],
    missState: null,
    trace: {
      route: 'KNOWLEDGE · Agentic RAG',
      status: '已完成',
      statusTone: 'ok',
      tools: [
        { name: 'rag_search × 2', detail: '并发双路召回 + 中文短语重排' },
        { name: 'kb_read_neighbor × 1', detail: '邻近分块 #1-#2 自动补全' },
      ],
      modelCalls: 3,
      modelLimit: 10,
      toolCalls: 3,
      toolLimit: 6,
      tokens: '2,180',
      duration: '1.42s',
    },
  },
  {
    id: 'miss_guard',
    tab: '无依据拒答',
    badge: 'KNOWLEDGE · MISS GUARD',
    badgeTone: 'warn',
    question: '我笔记里整理的 Kafka 消费者参数调优方案有哪些？',
    answerTitle: '知识库未覆盖，已触发拒答门禁',
    paragraphs: [
      '在当前授权知识库范围内未检索到与「Kafka 消费者参数调优」相关的可靠依据，不基于模型先验记忆补充或猜测作答。',
    ],
    inlineCites: [],
    citations: [],
    missState: {
      title: '未检索到可靠依据 · 已拦截引用下发',
      detail: '流式探测窗口识别拒答或低分未命中后自动阻断 Citations 落库，确保页面不出现无证据支撑的空白或错误引用。',
      actions: ['全库范围再搜一次', '转联网智能问答'],
    },
    trace: {
      route: 'KNOWLEDGE · 单跳门禁',
      status: '未命中（已拒答）',
      statusTone: 'warn',
      tools: [
        { name: 'HybridRetriever', detail: 'pgvector ≥ 0.45 与 BM25 均低于阈值' },
      ],
      modelCalls: 1,
      modelLimit: 10,
      toolCalls: 0,
      toolLimit: 6,
      tokens: '340',
      duration: '0.38s',
    },
  },
  {
    id: 'web_fetch',
    tab: '联网精读',
    badge: 'AGENT · WEB SEARCH + FETCH',
    badgeTone: 'ok',
    question: 'Spring Boot 3.3 里 RestClient 如何设置连接与读取超时？',
    answerTitle: '先检索定位，再安全抓取官方文档正文',
    paragraphs: [
      '通过 HttpComponentsClientHttpRequestFactory 或 JdkClientHttpRequestFactory 构造 ClientHttpRequestFactory，并在 RestClient.builder().requestFactory(...) 中显式配置 connectTimeout 与 readTimeout。',
    ],
    inlineCites: [1, 2],
    citations: [
      {
        index: 1,
        title: 'Spring Framework Reference · RestClient',
        meta: 'web_fetch 正文精读 · 2,140 tok',
        excerpt: '通过 OutboundUrlPolicy 私网校验与 Redirect.NEVER 逐跳重检后提取正文，流式读取封顶 512KB。',
      },
      {
        index: 2,
        title: 'Spring Boot 3.3 Release Notes',
        meta: 'web_search 主备容灾（Tavily → Bocha）',
        excerpt: '主源触发限流或超时时自动熔断并无缝切换至 Bocha 备用搜索源，冷却期满半开探测恢复。',
      },
    ],
    missState: null,
    trace: {
      route: 'AGENT · 公开联网',
      status: '已完成',
      statusTone: 'ok',
      tools: [
        { name: 'web_search × 1', detail: 'Tavily 主源 / Bocha 熔断兜底' },
        { name: 'web_fetch × 1', detail: 'SSRF 校验 + 302 逐跳重检 + Token 截断' },
      ],
      modelCalls: 2,
      modelLimit: 10,
      toolCalls: 2,
      toolLimit: 6,
      tokens: '2,890',
      duration: '1.86s',
    },
  },
]

const MODES = [
  {
    num: '01',
    tag: 'AUTO',
    name: '自动识别路由',
    summary: '依据提问意图、多轮历史指代与当前会话作用域自动判定链路；当私人知识库与公开检索存在歧义时主动澄清。',
    tools: ['QueryRewriteService 上下文指代消解', 'ConversationState 多轮主题跟踪'],
    boundary: '存在范围冲突时先澄清，绝不静默将私人笔记发送到公网搜索。',
  },
  {
    num: '02',
    tag: 'AGENT',
    name: '公开联网问答',
    summary: '面向实时资料与官方文档查证：先由主备搜索源定位 URL，再按需抓取目标页面完整正文并返回来源链接。',
    tools: ['web_search（Tavily 主 + Bocha 熔断备用）', 'web_fetch（SSRF 拦截 + 302 重检 + Token 截断）'],
    boundary: '装配节点强校验禁止挂载私人知识库端口，仅允许 80 / 443 公开站点出站。',
  },
  {
    num: '03',
    tag: 'KNOWLEDGE',
    name: '私域知识库问答',
    summary: '常规问题走低延迟混合单跳，对比与多主题复合问题自适应切入 ReAct 多跳并发检索与邻近分块精读。',
    tools: ['rag_search（pgvector + BM25 + 双字重排）', 'kb_read_neighbor（前后 1~2 块邻近精读）'],
    boundary: 'userId 与 scopeTags 强制由服务端 ToolContext 注入，无依据直接拒答。',
  },
]

const BENTO_ITEMS = [
  {
    wide: true,
    num: 'A',
    eyebrow: 'EXECUTION & OBSERVABILITY',
    title: 'ExecutionControl 配额硬控与可观测轨迹',
    desc: '单轮请求从受理、路由、检索到工具循环统一纳入 ExecutionControl 管控；面对并行多跳 rag_search，自定义 ScalingThreadPoolExecutor 优先扩容核心外工作线程处理并发，前端实时记录每步状态与消耗。',
    specs: [
      { label: '模型上限', value: '10 次' },
      { label: '工具上限', value: '6 次' },
      { label: '单工具超时', value: '15s' },
      { label: '全链路预算', value: '90s' },
    ],
  },
  {
    wide: false,
    num: 'B',
    eyebrow: 'HYBRID RETRIEVAL & MISS GUARD',
    title: '双路混合召回与拒答探测门禁',
    desc: '结合 pgvector 余弦相似度与 BM25 覆盖度校准，经中文双字短语重排后由 CitationAssembler 合并同文档相邻分块；流式首窗口探测非拒答后才下发引用，彻底消除误导性引用卡片。',
    specs: [
      { label: '公开消融集', value: 'CMRC 2018 · 150 题' },
      { label: '租户校验', value: 'userId + scopeTags' },
    ],
  },
  {
    wide: false,
    num: 'C',
    eyebrow: 'FAILOVER & EGRESS SECURITY',
    title: '主备自动熔断与出站四道防线',
    desc: 'FailoverWebSearchAdapter 在主源限流、鉴权失效或连续异常时立即冷却切换博查并在期满后半开恢复；web_fetch 显式关闭自动重定向，逐跳经 OutboundUrlPolicy 私网校验并流式限制 512KB。',
    specs: [
      { label: '熔断冷却', value: '300s 半开探测' },
      { label: '抓取上限', value: '512KB / 3 跳' },
    ],
  },
  {
    wide: false,
    num: 'D',
    eyebrow: 'ASYNC INGESTION & RECOVERY',
    title: 'RabbitMQ 异步入库与多轮单文档退回',
    desc: '文档解析与向量入库投递至 RabbitMQ，并由独立心跳调度池续租防止长文档被误判超时；多轮追问若在隐式继承的单文档范围 0 命中，自动回退当前授权标签重检。',
    specs: [
      { label: '入库租约', value: '20MB / 900s' },
      { label: '测试基线', value: '556 后端 + 59 前端' },
    ],
  },
]

const STACK_TAGS = [
  'Spring Boot 3.3',
  'JDK 17',
  'PostgreSQL 16 + pgvector',
  'RabbitMQ',
  'Vue 3 + Pinia',
  'SSE 流式协议',
  'JUnit 5',
  'Vitest',
]

const activeSceneId = ref(SCENES[0].id)
const traceReady = ref(false)
let pulseTimer = null

const currentScene = computed(
  () => SCENES.find((s) => s.id === activeSceneId.value) || SCENES[0],
)

function selectScene(id) {
  if (activeSceneId.value === id) return
  activeSceneId.value = id
  traceReady.value = false
  clearTimeout(pulseTimer)
  pulseTimer = setTimeout(() => {
    traceReady.value = true
  }, 40)
}

function goExperience() {
  router.push({ name: 'login', query: { redirect: '/chat' } })
}

function scrollToSection(id) {
  document.getElementById(id)?.scrollIntoView({ behavior: 'smooth', block: 'start' })
}

onMounted(() => {
  pulseTimer = setTimeout(() => {
    traceReady.value = true
  }, 140)
})

onBeforeUnmount(() => {
  clearTimeout(pulseTimer)
})
</script>

<template>
  <div class="landing" :class="{ 'is-dark': ui.isDark }">
    <!-- 顶栏：克制编辑感 -->
    <header class="topbar">
      <div class="container topbar-inner">
        <a href="#top" class="wordmark" @click.prevent="scrollToSection('top')">
          <RayBrandMark compact size="sm" />
        </a>

        <nav class="nav-links" aria-label="页面章节导航">
          <a href="#modes" @click.prevent="scrollToSection('modes')">模式边界</a>
          <a href="#capabilities" @click.prevent="scrollToSection('capabilities')">工程能力</a>
          <a href="#architecture" @click.prevent="scrollToSection('architecture')">技术架构</a>
        </nav>

        <div class="topbar-actions">
          <button
            type="button"
            class="icon-btn"
            :aria-label="ui.isDark ? '切换到浅色外观' : '切换到深色外观'"
            @click="ui.toggleTheme()"
          >
            <RayIcon :name="ui.isDark ? 'sun' : 'moon'" :size="15" />
          </button>
          <button type="button" class="btn-ink btn-sm" @click="goExperience">
            <span>进入体验</span>
            <RayIcon name="arrow-right" :size="14" />
          </button>
        </div>
      </div>
    </header>

    <main id="top">
      <!-- 1. Hero：左栏人文衬线定调 + 右栏 Claude Artifact 风格实时演示切片 -->
      <section class="hero container">
        <div class="hero-copy">
          <div class="eyebrow mono">
            <span>PERSONAL RAG &amp; AGENT SYSTEM</span>
          </div>

          <h1 class="hero-title">
            每一句回答，<br />
            <span class="terra">有据可查</span>，有迹可循。
          </h1>

          <p class="hero-desc">
            面向个人知识库与公开查证的工程级 Agent 工作台。将混合召回、多跳邻近精读、无依据主动拒答与执行配额观测收敛到同一套可控主链路中。
          </p>

          <div class="hero-cta">
            <button type="button" class="btn-ink btn-lg" @click="goExperience">
              <span>进入工作台体验</span>
              <RayIcon name="arrow-right" :size="15" />
            </button>
            <button type="button" class="btn-outline btn-lg" @click="scrollToSection('modes')">
              <span>阅读架构细节</span>
              <RayIcon name="arrow-down" :size="15" />
            </button>
          </div>

          <dl class="fact-strip">
            <div class="fact-item">
              <dt>硬配额治理</dt>
              <dd class="mono">10 模型 · 6 工具 · 90s</dd>
            </div>
            <div class="fact-item">
              <dt>权限边界</dt>
              <dd>私域与公网工具强互斥</dd>
            </div>
            <div class="fact-item">
              <dt>工程基线</dt>
              <dd class="mono">556 后端 + 59 前端测试</dd>
            </div>
          </dl>
        </div>

        <!-- 右侧：Claude 对话 / Artifact 窗口风格产品切片 -->
        <div class="artifact-window" aria-label="RayAgent 真实执行切片演示">
          <div class="aw-header">
            <div class="aw-tabs" role="tablist" aria-label="演示场景切换">
              <button
                v-for="scene in SCENES"
                :key="scene.id"
                type="button"
                role="tab"
                class="aw-tab"
                :class="{ active: activeSceneId === scene.id }"
                :aria-selected="activeSceneId === scene.id"
                @click="selectScene(scene.id)"
              >
                {{ scene.tab }}
              </button>
            </div>
            <span class="aw-badge mono" :class="currentScene.badgeTone">
              {{ currentScene.badge }}
            </span>
          </div>

          <div class="aw-body">
            <!-- 用户问题条 -->
            <div class="aw-prompt">
              <span class="aw-role mono">USER</span>
              <p class="aw-question">{{ currentScene.question }}</p>
            </div>

            <!-- 助手回答与结构化依据 -->
            <div class="aw-response">
              <div class="aw-res-meta">
                <span class="aw-role-dot" aria-hidden="true"></span>
                <span class="aw-res-title">{{ currentScene.answerTitle }}</span>
              </div>

              <div class="aw-paragraphs">
                <p v-for="(p, idx) in currentScene.paragraphs" :key="idx">
                  {{ p }}<sup v-if="currentScene.inlineCites[idx]" class="cite-mark mono">[{{ currentScene.inlineCites[idx] }}]</sup>
                </p>
              </div>

              <!-- 命中引用纸卡 -->
              <div v-if="currentScene.citations.length" class="aw-cites">
                <div v-for="cite in currentScene.citations" :key="cite.index" class="aw-cite-item">
                  <div class="aw-cite-head">
                    <span class="aw-cite-idx mono">[{{ cite.index }}]</span>
                    <span class="aw-cite-name">{{ cite.title }}</span>
                    <span class="aw-cite-meta mono">{{ cite.meta }}</span>
                  </div>
                  <p class="aw-cite-excerpt">{{ cite.excerpt }}</p>
                </div>
              </div>

              <!-- 无依据拒答：空引用占位框 -->
              <div v-else-if="currentScene.missState" class="aw-miss">
                <div class="aw-miss-top">
                  <RayIcon name="ban" :size="14" />
                  <span>{{ currentScene.missState.title }}</span>
                </div>
                <p class="aw-miss-desc">{{ currentScene.missState.detail }}</p>
                <div class="aw-miss-actions">
                  <span v-for="act in currentScene.missState.actions" :key="act" class="aw-miss-tag">
                    {{ act }}
                  </span>
                </div>
              </div>
            </div>

            <!-- 常驻 ExecutionTrace 仪表栏 -->
            <div class="aw-trace" :class="{ ready: traceReady }">
              <div class="aw-trace-head">
                <div class="aw-trace-left">
                  <span class="trace-led" :class="currentScene.trace.statusTone"></span>
                  <span class="mono aw-trace-label">ExecutionTrace</span>
                  <span class="aw-trace-route mono">{{ currentScene.trace.route }}</span>
                </div>
                <div class="aw-trace-right mono">
                  <span>{{ currentScene.trace.status }}</span>
                  <span>·</span>
                  <span>{{ currentScene.trace.duration }}</span>
                  <span>·</span>
                  <span>{{ currentScene.trace.tokens }} tok</span>
                </div>
              </div>

              <div class="aw-quotas">
                <div class="aw-quota">
                  <span class="aw-quota-k">模型配额</span>
                  <div class="aw-dots" :aria-label="`模型调用 ${currentScene.trace.modelCalls}/${currentScene.trace.modelLimit}`">
                    <span
                      v-for="n in currentScene.trace.modelLimit"
                      :key="'m' + n"
                      class="aw-dot"
                      :class="{ on: n <= currentScene.trace.modelCalls }"
                    ></span>
                  </div>
                  <span class="aw-quota-v mono">{{ currentScene.trace.modelCalls }}/{{ currentScene.trace.modelLimit }}</span>
                </div>

                <div class="aw-quota">
                  <span class="aw-quota-k">工具配额</span>
                  <div class="aw-dots" :aria-label="`工具调用 ${currentScene.trace.toolCalls}/${currentScene.trace.toolLimit}`">
                    <span
                      v-for="n in currentScene.trace.toolLimit"
                      :key="'t' + n"
                      class="aw-dot tool"
                      :class="{ on: n <= currentScene.trace.toolCalls }"
                    ></span>
                  </div>
                  <span class="aw-quota-v mono">{{ currentScene.trace.toolCalls }}/{{ currentScene.trace.toolLimit }}</span>
                </div>
              </div>

              <div class="aw-steps">
                <div v-for="(step, idx) in currentScene.trace.tools" :key="idx" class="aw-step">
                  <span class="aw-step-check mono">✓</span>
                  <span class="aw-step-name mono">{{ step.name }}</span>
                  <span class="aw-step-detail">{{ step.detail }}</span>
                </div>
              </div>
            </div>
          </div>
        </div>
      </section>

      <!-- 2. 模式边界 -->
      <section id="modes" class="section border-band">
        <div class="container">
          <header class="sec-head">
            <span class="sec-kicker mono">01 / MODE BOUNDARIES</span>
            <h2>三种对话模式，权限边界先于模型生成</h2>
            <p>
              不允许在同一轮对话中默认混装私人知识库与公开联网搜索；所有装配条件均在领域节点完成静态校验。
            </p>
          </header>

          <div class="modes-grid">
            <article v-for="mode in MODES" :key="mode.id" class="mode-card">
              <div class="mode-top">
                <span class="mode-num mono">{{ mode.num }}</span>
                <span class="mode-tag mono">{{ mode.tag }}</span>
              </div>
              <h3>{{ mode.name }}</h3>
              <p class="mode-summary">{{ mode.summary }}</p>

              <ul class="mode-tools">
                <li v-for="t in mode.tools" :key="t">
                  <span class="tool-bullet mono">—</span>
                  <span>{{ t }}</span>
                </li>
              </ul>

              <div class="mode-rule">
                <RayIcon name="shield" :size="14" class="rule-icon" />
                <span>{{ mode.boundary }}</span>
              </div>
            </article>
          </div>
        </div>
      </section>

      <!-- 3. 工程深度 -->
      <section id="capabilities" class="section">
        <div class="container">
          <header class="sec-head">
            <span class="sec-kicker mono">02 / ENGINEERING DEPTH</span>
            <h2>围绕可控性、准确度与安全边界设计</h2>
            <p>
              核心组件均配有自动化回归与消融基线，而非单次 Prompt 封装。
            </p>
          </header>

          <div class="bento-grid">
            <article
              v-for="item in BENTO_ITEMS"
              :key="item.title"
              class="bento-card"
              :class="{ wide: item.wide }"
            >
              <div class="bento-top">
                <span class="bento-num mono">{{ item.num }}</span>
                <span class="bento-eyebrow mono">{{ item.eyebrow }}</span>
              </div>
              <h3>{{ item.title }}</h3>
              <p>{{ item.desc }}</p>
              <div class="bento-specs">
                <div v-for="spec in item.specs" :key="spec.label" class="spec-item">
                  <span class="spec-k">{{ spec.label }}</span>
                  <span class="spec-v mono">{{ spec.value }}</span>
                </div>
              </div>
            </article>
          </div>
        </div>
      </section>

      <!-- 4. 技术栈与收尾入口 -->
      <section id="architecture" class="section border-band">
        <div class="container">
          <div class="arch-layout">
            <div class="arch-copy">
              <span class="sec-kicker mono">03 / ARCHITECTURE &amp; ENTRY</span>
              <h2>简洁清晰的分层与全栈交付</h2>
              <p>
                后端遵循高内聚领域分层设计：<code class="mono">domain</code> 保持纯 Java 检索、重排与调度抽象，
                <code class="mono">application</code> 承载用例编排与出站安全策略，
                <code class="mono">runtime</code> 负责 PGVector、RabbitMQ、SMTP 与 SSE 流式网关；前端以 Vue 3 构建流式增量解析与可执行轨迹面板。
              </p>

              <div class="stack-row">
                <span v-for="tech in STACK_TAGS" :key="tech" class="stack-chip mono">{{ tech }}</span>
              </div>
            </div>

            <div class="cta-panel">
              <h3>进入工作台实时体验</h3>
              <p>
                通过标准账号认证进入个人会话区，可上传测试文档、验证多跳对比问答、查看引用合并与完整执行轨迹。
              </p>
              <button type="button" class="btn-ink btn-lg btn-block" @click="goExperience">
                <span>前往登录 /chat</span>
                <RayIcon name="arrow-right" :size="15" />
              </button>
            </div>
          </div>
        </div>
      </section>
    </main>

    <footer class="footer container">
      <div class="footer-left">
        <RayBrandMark compact size="sm" />
        <span class="footer-sep">·</span>
        <span>Personal RAG &amp; Agent Workbench</span>
      </div>
      <div class="footer-right mono">
        Spring Boot 3.3 · JDK 17 · pgvector · RabbitMQ · Vue 3
      </div>
    </footer>
  </div>
</template>

<style scoped>
/* ── Claude / Anthropic 暖宣纸编辑美学局部令牌 ── */
.landing {
  --c-bg: #faf9f5;
  --c-surface: #efe9de;
  --c-card: #fcfaf6;
  --c-card-sub: #f4efe6;
  --c-border: rgba(20, 20, 19, 0.10);
  --c-border-strong: rgba(20, 20, 19, 0.20);
  --c-ink: #141413;
  --c-text: #44423d;
  --c-dim: #78746c;
  --c-terra: #cc785c;
  --c-terra-hover: #b66347;
  --c-terra-soft: rgba(204, 120, 92, 0.12);
  --c-ok: #2c6a4a;
  --c-ok-soft: rgba(44, 106, 74, 0.10);
  --c-warn: #9b5916;
  --c-warn-soft: rgba(155, 89, 22, 0.10);
  --c-btn-bg: #cc785c;
  --c-btn-fg: #faf9f5;
  --c-btn-hover: #b66347;
  --serif: Georgia, "STZhongsong", "Source Han Serif SC", "Noto Serif SC", "Songti SC", "PingFang SC", serif;
  --sans: -apple-system, BlinkMacSystemFont, "Segoe UI", "PingFang SC", "Hiragino Sans GB", "Microsoft YaHei", sans-serif;

  min-height: 100%;
  background: var(--c-bg);
  color: var(--c-ink);
  font-family: var(--sans);
  font-size: 16px;
  line-height: 1.72;
  overflow-x: clip;
  -webkit-font-smoothing: antialiased;
}

.landing.is-dark {
  --c-bg: #0b0e17;
  --c-surface: #121726;
  --c-card: rgba(18, 24, 40, 0.86);
  --c-card-sub: #101524;
  --c-border: rgba(148, 163, 184, 0.14);
  --c-border-strong: rgba(148, 163, 184, 0.28);
  --c-ink: #e8ecf5;
  --c-text: #a2adc4;
  --c-dim: #6e7a94;
  --c-terra: #7da2f8;
  --c-terra-hover: #9bb8ff;
  --c-terra-soft: rgba(125, 162, 248, 0.15);
  --c-ok: #5fd4a3;
  --c-ok-soft: rgba(95, 212, 163, 0.13);
  --c-warn: #f0b86e;
  --c-warn-soft: rgba(240, 184, 110, 0.13);
  --c-btn-bg: #7da2f8;
  --c-btn-fg: #080c16;
  --c-btn-hover: #9bb8ff;
  background:
    radial-gradient(680px 480px at 92% 94%, rgba(140, 186, 255, 0.14), transparent 64%),
    radial-gradient(760px 520px at 80% 82%, rgba(102, 134, 240, 0.10), transparent 66%),
    var(--c-bg);
}

.mono {
  font-family: var(--mono);
}

.container {
  width: 100%;
  max-width: 1180px;
  margin: 0 auto;
  padding: 0 28px;
}

/* ── 顶栏 ── */
.topbar {
  position: sticky;
  top: 0;
  z-index: var(--z-topbar);
  background: color-mix(in srgb, var(--c-bg) 88%, transparent);
  backdrop-filter: blur(12px);
  -webkit-backdrop-filter: blur(12px);
  border-bottom: 1px solid var(--c-border);
}

.topbar-inner {
  height: 64px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 20px;
}

.wordmark {
  display: inline-flex;
  align-items: baseline;
  gap: 9px;
  color: var(--c-ink);
  text-decoration: none;
}

.wordmark-dot {
  width: 8px;
  height: 8px;
  border-radius: 2px;
  background: var(--c-terra);
  align-self: center;
}

.wordmark-name {
  font-family: var(--serif);
  font-size: 19px;
  font-weight: 600;
  letter-spacing: -0.02em;
  color: var(--c-ink);
}

.wordmark-sub {
  font-size: 11px;
  color: var(--c-dim);
  letter-spacing: 0.04em;
}

.nav-links {
  display: flex;
  align-items: center;
  gap: 32px;
}

.nav-links a {
  font-size: 14px;
  font-weight: 500;
  color: var(--c-text);
  text-decoration: none;
  transition: color 150ms ease;
}

.nav-links a:hover {
  color: var(--c-ink);
}

.topbar-actions {
  display: flex;
  align-items: center;
  gap: 10px;
}

.icon-btn {
  width: 34px;
  height: 34px;
  border-radius: 8px;
  border: 1px solid var(--c-border);
  background: transparent;
  color: var(--c-text);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  transition: border-color 150ms ease, color 150ms ease, background 150ms ease;
}

.icon-btn:hover {
  border-color: var(--c-border-strong);
  color: var(--c-ink);
  background: var(--c-surface);
}

.btn-ink,
.btn-outline {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 8px;
  border-radius: 8px;
  font-weight: 500;
  white-space: nowrap;
  transition: background 150ms ease, border-color 150ms ease, color 150ms ease;
}

.btn-sm {
  height: 34px;
  padding: 0 14px;
  font-size: 13px;
}

.btn-lg {
  height: 46px;
  padding: 0 20px;
  font-size: 15px;
}

.btn-block {
  width: 100%;
}

.btn-ink {
  background: var(--c-btn-bg);
  color: var(--c-btn-fg);
  border: 1px solid var(--c-btn-bg);
}

.btn-ink:hover {
  background: var(--c-btn-hover);
  border-color: var(--c-btn-hover);
}

.btn-outline {
  background: transparent;
  color: var(--c-ink);
  border: 1px solid var(--c-border-strong);
}

.btn-outline:hover {
  background: var(--c-surface);
}

/* ── Hero ── */
.hero {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1.16fr);
  gap: 52px;
  align-items: center;
  padding-top: 64px;
  padding-bottom: 84px;
}

.eyebrow {
  font-size: 11px;
  font-weight: 600;
  letter-spacing: 0.12em;
  color: var(--c-terra);
  margin-bottom: 18px;
}

.hero-title {
  font-family: var(--serif);
  font-size: clamp(36px, 4.3vw, 52px);
  line-height: 1.16;
  letter-spacing: -0.025em;
  font-weight: 500;
  color: var(--c-ink);
  margin-bottom: 20px;
}

.terra {
  color: var(--c-terra);
}

.hero-desc {
  font-size: 16.5px;
  line-height: 1.75;
  color: var(--c-text);
  margin-bottom: 30px;
  max-width: 490px;
}

.hero-cta {
  display: flex;
  flex-wrap: wrap;
  gap: 12px;
  margin-bottom: 38px;
}

.fact-strip {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 14px;
  padding-top: 22px;
  border-top: 1px solid var(--c-border);
}

.fact-item dt {
  font-size: 12px;
  color: var(--c-dim);
  margin-bottom: 3px;
}

.fact-item dd {
  font-size: 13px;
  font-weight: 500;
  color: var(--c-ink);
}

/* ── Claude Artifact 工作台窗口 ── */
.artifact-window {
  background: var(--c-card);
  border: 1px solid var(--c-border);
  border-radius: 12px;
  box-shadow: 0 18px 44px rgba(20, 20, 19, 0.06), 0 2px 6px rgba(20, 20, 19, 0.03);
  overflow: hidden;
}

.landing.is-dark .artifact-window {
  box-shadow: 0 20px 50px rgba(0, 0, 0, 0.35);
}

.aw-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  padding: 0 18px;
  background: var(--c-card-sub);
  border-bottom: 1px solid var(--c-border);
}

.aw-tabs {
  display: flex;
  align-items: center;
  gap: 20px;
}

.aw-tab {
  position: relative;
  padding: 13px 2px;
  font-size: 13px;
  font-weight: 500;
  color: var(--c-dim);
  transition: color 150ms ease;
}

.aw-tab:hover {
  color: var(--c-ink);
}

.aw-tab.active {
  color: var(--c-ink);
  font-weight: 600;
}

.aw-tab.active::after {
  content: "";
  position: absolute;
  left: 0;
  right: 0;
  bottom: -1px;
  height: 2px;
  background: var(--c-terra);
}

.aw-badge {
  font-size: 10.5px;
  font-weight: 600;
  letter-spacing: 0.04em;
  padding: 3px 8px;
  border-radius: 5px;
}

.aw-badge.accent {
  color: var(--c-terra);
  background: var(--c-terra-soft);
}

.aw-badge.warn {
  color: var(--c-warn);
  background: var(--c-warn-soft);
}

.aw-badge.ok {
  color: var(--c-ok);
  background: var(--c-ok-soft);
}

.aw-body {
  padding: 18px;
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.aw-prompt {
  display: flex;
  align-items: baseline;
  gap: 10px;
  padding: 10px 14px;
  background: var(--c-surface);
  border-radius: 8px;
  border: 1px solid var(--c-border);
}

.aw-role {
  font-size: 10px;
  font-weight: 700;
  letter-spacing: 0.08em;
  color: var(--c-dim);
  flex: none;
}

.aw-question {
  font-size: 14px;
  line-height: 1.55;
  color: var(--c-ink);
  font-weight: 500;
}

.aw-response {
  padding: 2px 2px 0;
}

.aw-res-meta {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 8px;
}

.aw-role-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--c-terra);
}

.aw-res-title {
  font-family: var(--serif);
  font-size: 14px;
  font-weight: 600;
  color: var(--c-ink);
}

.aw-paragraphs p {
  font-size: 14px;
  line-height: 1.68;
  color: var(--c-text);
  margin-bottom: 6px;
}

.aw-paragraphs p:last-child {
  margin-bottom: 12px;
}

.cite-mark {
  font-size: 11px;
  font-weight: 600;
  color: var(--c-terra);
  margin-left: 2px;
}

.aw-cites {
  display: grid;
  gap: 8px;
}

.aw-cite-item {
  padding: 9px 12px;
  border-radius: 8px;
  background: var(--c-card-sub);
  border: 1px solid var(--c-border);
}

.aw-cite-head {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 2px;
}

.aw-cite-idx {
  font-size: 11px;
  font-weight: 700;
  color: var(--c-terra);
}

.aw-cite-name {
  font-size: 13px;
  font-weight: 600;
  color: var(--c-ink);
}

.aw-cite-meta {
  font-size: 11px;
  color: var(--c-dim);
  margin-left: auto;
}

.aw-cite-excerpt {
  font-size: 12.5px;
  line-height: 1.55;
  color: var(--c-text);
}

.aw-miss {
  padding: 12px 14px;
  border-radius: 8px;
  border: 1px dashed var(--c-border-strong);
  background: var(--c-card-sub);
}

.aw-miss-top {
  display: flex;
  align-items: center;
  gap: 7px;
  font-size: 13px;
  font-weight: 600;
  color: var(--c-warn);
  margin-bottom: 4px;
}

.aw-miss-desc {
  font-size: 12.5px;
  line-height: 1.58;
  color: var(--c-text);
  margin-bottom: 9px;
}

.aw-miss-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}

.aw-miss-tag {
  font-size: 11.5px;
  padding: 3px 10px;
  border-radius: 6px;
  background: var(--c-card);
  border: 1px solid var(--c-border);
  color: var(--c-text);
}

/* ── 执行轨迹区 ── */
.aw-trace {
  padding: 12px 14px;
  border-radius: 8px;
  background: var(--c-card-sub);
  border: 1px solid var(--c-border);
  transition: border-color 220ms ease;
}

.aw-trace.ready {
  border-color: var(--c-border-strong);
}

.aw-trace-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 10px;
}

.aw-trace-left {
  display: flex;
  align-items: center;
  gap: 8px;
}

.trace-led {
  width: 7px;
  height: 7px;
  border-radius: 50%;
}

.trace-led.ok { background: var(--c-ok); }
.trace-led.warn { background: var(--c-warn); }

.aw-trace-label {
  font-size: 12px;
  font-weight: 600;
  color: var(--c-ink);
}

.aw-trace-route {
  font-size: 11px;
  color: var(--c-dim);
}

.aw-trace-right {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 11px;
  color: var(--c-dim);
}

.aw-quotas {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
  padding-bottom: 10px;
  margin-bottom: 10px;
  border-bottom: 1px solid var(--c-border);
}

.aw-quota {
  display: flex;
  align-items: center;
  gap: 8px;
}

.aw-quota-k {
  font-size: 11.5px;
  color: var(--c-dim);
  white-space: nowrap;
}

.aw-dots {
  display: flex;
  align-items: center;
  gap: 3px;
}

.aw-dot {
  width: 6px;
  height: 6px;
  border-radius: 1.5px;
  background: var(--c-border-strong);
}

.aw-dot.on {
  background: var(--c-ink);
}

.aw-dot.tool.on {
  background: var(--c-terra);
}

.aw-quota-v {
  font-size: 11px;
  font-weight: 600;
  color: var(--c-ink);
  margin-left: auto;
}

.aw-steps {
  display: grid;
  gap: 4px;
}

.aw-step {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 12px;
}

.aw-step-check {
  color: var(--c-ok);
  font-weight: 700;
}

.aw-step-name {
  font-weight: 600;
  color: var(--c-ink);
}

.aw-step-detail {
  color: var(--c-dim);
}

/* ── 章节排版 ── */
.section {
  padding: 84px 0;
}

.border-band {
  background: var(--c-surface);
  border-top: 1px solid var(--c-border);
  border-bottom: 1px solid var(--c-border);
}

.sec-head {
  max-width: 680px;
  margin-bottom: 40px;
}

.sec-kicker {
  display: inline-block;
  font-size: 11px;
  font-weight: 600;
  letter-spacing: 0.1em;
  color: var(--c-terra);
  margin-bottom: 10px;
}

.sec-head h2 {
  font-family: var(--serif);
  font-size: clamp(26px, 3vw, 34px);
  line-height: 1.24;
  letter-spacing: -0.02em;
  font-weight: 500;
  color: var(--c-ink);
  margin-bottom: 12px;
}

.sec-head p {
  font-size: 16px;
  line-height: 1.72;
  color: var(--c-text);
}

/* ── 三模式卡片 ── */
.modes-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 20px;
}

.mode-card {
  background: var(--c-card);
  border: 1px solid var(--c-border);
  border-radius: 12px;
  padding: 26px;
  display: flex;
  flex-direction: column;
}

.mode-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding-bottom: 14px;
  margin-bottom: 16px;
  border-bottom: 1px solid var(--c-border);
}

.mode-num {
  font-size: 12px;
  font-weight: 600;
  color: var(--c-terra);
}

.mode-tag {
  font-size: 11px;
  font-weight: 600;
  color: var(--c-dim);
  letter-spacing: 0.06em;
}

.mode-card h3 {
  font-family: var(--serif);
  font-size: 20px;
  font-weight: 600;
  color: var(--c-ink);
  margin-bottom: 10px;
}

.mode-summary {
  font-size: 15px;
  line-height: 1.68;
  color: var(--c-text);
  margin-bottom: 18px;
}

.mode-tools {
  list-style: none;
  display: grid;
  gap: 8px;
  margin-bottom: 20px;
  font-size: 14px;
  color: var(--c-ink);
}

.mode-tools li {
  display: flex;
  align-items: flex-start;
  gap: 8px;
}

.tool-bullet {
  color: var(--c-terra);
  flex: none;
}

.mode-rule {
  margin-top: auto;
  display: flex;
  align-items: flex-start;
  gap: 8px;
  padding: 10px 12px;
  border-radius: 8px;
  background: var(--c-card-sub);
  border: 1px solid var(--c-border);
  font-size: 13px;
  line-height: 1.55;
  color: var(--c-text);
}

.rule-icon {
  color: var(--c-dim);
  margin-top: 3px;
  flex: none;
}

/* ── Bento 网格 ── */
.bento-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 20px;
}

.bento-card {
  background: var(--c-card);
  border: 1px solid var(--c-border);
  border-radius: 12px;
  padding: 28px;
  display: flex;
  flex-direction: column;
}

.bento-card.wide {
  grid-column: span 2;
}

.bento-top {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-bottom: 12px;
}

.bento-num {
  font-size: 11px;
  font-weight: 700;
  color: var(--c-terra);
  padding: 2px 7px;
  border-radius: 4px;
  background: var(--c-terra-soft);
}

.bento-eyebrow {
  font-size: 11px;
  font-weight: 600;
  color: var(--c-dim);
  letter-spacing: 0.08em;
}

.bento-card h3 {
  font-family: var(--serif);
  font-size: 20px;
  font-weight: 600;
  color: var(--c-ink);
  margin-bottom: 10px;
}

.bento-card p {
  font-size: 15px;
  line-height: 1.7;
  color: var(--c-text);
  margin-bottom: 20px;
}

.bento-specs {
  margin-top: auto;
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
}

.spec-item {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  padding: 6px 12px;
  border-radius: 6px;
  background: var(--c-card-sub);
  border: 1px solid var(--c-border);
  font-size: 12.5px;
}

.spec-k { color: var(--c-dim); }
.spec-v { font-weight: 600; color: var(--c-ink); }

/* ── 架构与 CTA ── */
.arch-layout {
  display: grid;
  grid-template-columns: minmax(0, 1.32fr) minmax(0, 0.9fr);
  gap: 36px;
  align-items: center;
}

.arch-copy h2 {
  font-family: var(--serif);
  font-size: clamp(26px, 3vw, 32px);
  line-height: 1.25;
  font-weight: 500;
  color: var(--c-ink);
  margin-bottom: 14px;
}

.arch-copy p {
  font-size: 16px;
  line-height: 1.75;
  color: var(--c-text);
  margin-bottom: 22px;
}

.arch-copy code {
  font-size: 14px;
  padding: 1px 6px;
  border-radius: 4px;
  background: var(--c-card);
  border: 1px solid var(--c-border);
  color: var(--c-ink);
}

.stack-row {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}

.stack-chip {
  font-size: 12px;
  font-weight: 500;
  padding: 6px 12px;
  border-radius: 6px;
  background: var(--c-card);
  border: 1px solid var(--c-border);
  color: var(--c-ink);
}

.cta-panel {
  background: var(--c-card);
  border: 1px solid var(--c-border-strong);
  border-radius: 12px;
  padding: 30px;
}

.cta-panel h3 {
  font-family: var(--serif);
  font-size: 21px;
  font-weight: 600;
  color: var(--c-ink);
  margin-bottom: 10px;
}

.cta-panel p {
  font-size: 15px;
  line-height: 1.68;
  color: var(--c-text);
  margin-bottom: 22px;
}

/* ── 页脚 ── */
.footer {
  padding-top: 28px;
  padding-bottom: 36px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  flex-wrap: wrap;
  font-size: 12.5px;
  color: var(--c-dim);
}

.footer-left {
  display: flex;
  align-items: center;
  gap: 10px;
}

.footer-sep {
  opacity: 0.45;
}

/* ── 响应式 ── */
@media (max-width: 1040px) {
  .hero {
    grid-template-columns: 1fr;
    gap: 36px;
    padding-top: 40px;
    padding-bottom: 60px;
  }

  .modes-grid,
  .bento-grid,
  .arch-layout {
    grid-template-columns: 1fr;
  }

  .bento-card.wide {
    grid-column: span 1;
  }
}

@media (max-width: 680px) {
  .container {
    padding: 0 18px;
  }

  .nav-links {
    display: none;
  }

  .fact-strip,
  .aw-quotas {
    grid-template-columns: 1fr;
  }

  .section {
    padding: 58px 0;
  }
}
</style>
