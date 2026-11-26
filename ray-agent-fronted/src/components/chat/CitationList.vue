<script setup>
import { computed } from 'vue'

import RayIcon from '@/components/ui/RayIcon.vue'
import { mergeAdjacentCitations, simLevel, simPercent } from '@/utils/citations'

/**
 * 引用卡片列表
 *
 * 命中时展示 3 张（每文档只留最相关的一张），未命中时展示 5 张低分线索 + 两个出口按钮，
 * 档位与合并规则沿用旧版 simLevel / mergeAdjacentCitations / contentsOverlap。
 */
const props = defineProps({
  citations: { type: Array, default: () => [] },
  /** 未命中：换标题文案、放宽到 5 张、追加双出口按钮 */
  miss: { type: Boolean, default: false },
  /** 双出口按钮的忙碌态（避免重复点击建多个会话） */
  transferring: { type: Boolean, default: false },
})

const emit = defineEmits(['open', 'retry-full', 'transfer-agent'])

const cards = computed(() =>
  mergeAdjacentCitations(props.citations || [], { limit: props.miss ? 5 : 3 }),
)

/** 片段预览：折叠空白并截断，避免卡片高度失控 */
function preview(text) {
  const flat = String(text || '').replace(/\s+/g, ' ').trim()
  return flat.length > 120 ? `${flat.slice(0, 120)}…` : flat
}

function chunkLabel(citation) {
  const count = citation.chunkIds?.length || (citation.chunkId != null ? 1 : 0)
  if (!count) return ''
  const first = citation.chunkIds?.[0] ?? citation.chunkId
  return `${count} 个片段${first != null ? ` · 定位 ${first}` : ''}`
}
</script>

<template>
  <div v-if="cards.length || miss" class="citations">
    <p class="citations-head">
      <span class="tag" :class="miss ? 'miss' : 'hit'">
        {{ miss ? `未命中线索 ${cards.length} 张` : `来源 ${cards.length} 张` }}
      </span>
      <span class="head-text">
        {{
          miss
            ? '没有找到足够相关的内容，以下为接近的片段（可点击定位）'
            : '检索到的笔记片段（点击可跳转原文并高亮命中位置）'
        }}
      </span>
    </p>

    <div v-if="cards.length" class="source-cards">
      <button
        v-for="citation in cards"
        :key="`${citation.documentId}-${citation.index}`"
        type="button"
        class="source-card"
        :aria-label="`打开文档 ${citation.documentTitle}，相似度 ${simPercent(citation.similarity)}`"
        :title="'点击跳转原文并高亮命中位置'"
        @click="emit('open', citation)"
      >
        <!-- 相似度徽章只在有【语义】相似度时显示：只有关键词命中的分块没有余弦相似度，
             显示 0% 会让人以为检索坏了，显示归一化后的关键词分又会虚高 -->
        <span
          v-if="Number(citation.similarity) > 0"
          class="sim-badge"
          :class="simLevel(citation.similarity)"
        >
          {{ simPercent(citation.similarity) }}
        </span>
        <span class="src-top">
          <RayIcon name="file-text" :size="14" />
          <span class="src-title">{{ citation.documentTitle }}</span>
        </span>
        <span class="src-body">{{ preview(citation.content) }}</span>
        <span class="src-meta">{{ chunkLabel(citation) }}</span>
      </button>
    </div>

    <div v-if="miss" class="exit-btns">
      <p class="exit-prompt">知识库没有可靠答案，要使用联网搜索继续这个问题吗？</p>
      <button
        type="button"
        class="exit-btn primary"
        :disabled="transferring"
        @click="emit('retry-full')"
      >
        全库再搜一次
      </button>
      <button
        type="button"
        class="exit-btn success"
        :disabled="transferring"
        @click="emit('transfer-agent')"
      >
        联网搜索此问题
      </button>
    </div>
  </div>
</template>

<style scoped>
.citations {
  margin-top: 12px;
  padding-top: 10px;
  border-top: 1px dashed var(--border-2);
}

.citations-head {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 8px;
  font-size: 12px;
  color: var(--text-dim);
}

.tag {
  padding: 1px 8px;
  border-radius: var(--radius-pill);
  font-size: 11px;
  font-weight: 600;
}

.tag.hit {
  color: var(--accent);
  background: var(--accent-soft);
}

.tag.miss {
  color: var(--warn);
  background: color-mix(in srgb, var(--warn) 14%, transparent);
}

.head-text {
  min-width: 0;
}

.source-cards {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(200px, 1fr));
  gap: 8px;
}

.exit-prompt {
  flex-basis: 100%;
  font-size: 12px;
  color: var(--text-muted);
}

.source-card {
  position: relative;
  display: grid;
  gap: 6px;
  padding: 12px 14px;
  text-align: left;
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  background: var(--bg-2);
  box-shadow: var(--shadow-lv1);
  transition: border-color var(--fast), background var(--fast), transform var(--fast), box-shadow var(--fast);
}

.source-card:hover {
  border-color: color-mix(in srgb, var(--accent) 35%, var(--border));
  background: var(--bg-3);
  transform: translateY(-2px);
  box-shadow: var(--shadow-lv2);
}

.sim-badge {
  position: absolute;
  top: 8px;
  right: 8px;
  padding: 1px 6px;
  border-radius: var(--radius-pill);
  font-size: 10px;
  font-weight: 700;
}

.sim-badge.high {
  color: var(--ok);
  background: color-mix(in srgb, var(--ok) 14%, transparent);
}

.sim-badge.mid {
  color: var(--accent);
  background: var(--accent-soft);
}

.sim-badge.low {
  color: var(--text-dim);
  background: var(--hover);
}

.src-top {
  display: flex;
  align-items: center;
  gap: 6px;
  padding-right: 44px;
  min-width: 0;
}

.src-title {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--text);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.src-body {
  font-size: 12px;
  line-height: 1.55;
  color: var(--text-muted);
  display: -webkit-box;
  -webkit-line-clamp: 3;
  line-clamp: 3;
  -webkit-box-orient: vertical;
  overflow: hidden;
}

.src-meta {
  font-family: var(--mono);
  font-size: 10.5px;
  color: var(--text-dim);
}

.exit-btns {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
  margin-top: 10px;
}

.exit-btn {
  height: 32px;
  padding: 0 14px;
  border-radius: var(--radius-md);
  border: 1px solid var(--border-2);
  background: var(--input-bg);
  color: var(--text);
  font-size: 12.5px;
  font-weight: 500;
  transition: background var(--fast), border-color var(--fast), color var(--fast);
}

.exit-btn:hover:not(:disabled) {
  border-color: var(--border-strong);
  background: var(--hover);
}

.exit-btn:disabled {
  opacity: 0.55;
  cursor: not-allowed;
}

.exit-btn.primary {
  color: var(--accent);
  border-color: color-mix(in srgb, var(--accent) 40%, transparent);
  background: var(--accent-soft);
}

.exit-btn.success {
  color: var(--ok);
  border-color: color-mix(in srgb, var(--ok) 38%, transparent);
  background: color-mix(in srgb, var(--ok) 12%, transparent);
}
</style>
