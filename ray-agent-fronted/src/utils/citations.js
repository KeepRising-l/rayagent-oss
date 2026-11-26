/**
 * 引用片段（citation）处理
 *
 * 迁移自旧版 index.html 的 contentsOverlap(2492) / mergeAdjacentCitations(2512) / simLevel(2549)。
 * 为什么保留这套「去重 + 合并」：后端按 chunk 召回，同一段笔记常被切成相邻块一起命中，
 * 不合并的话用户会看到三张几乎一样的卡片，可信度反而下降。
 */

/** 判定两段文本是否重叠（同文档的相邻 chunk 常有几十字的重合） */
export function contentsOverlap(a, b) {
  if (!a || !b) return false
  if (a === b) return true
  if (a.includes(b) || b.includes(a)) return true

  // 采样窗口：每 6 个字符取 10 字，命中即认为重叠；比逐字比对快得多
  const W = 10
  const shorter = a.length <= b.length ? a : b
  const longer = a.length <= b.length ? b : a
  if (shorter.length < W) return false
  for (let i = 0; i + W <= shorter.length; i += 6) {
    if (longer.includes(shorter.slice(i, i + W))) return true
  }

  // 相邻块特征：一段的后缀 ≈ 另一段的前缀
  const maxK = Math.min(40, shorter.length, longer.length)
  for (let k = maxK; k >= 8; k--) {
    if (shorter.slice(-k) === longer.slice(0, k)) return true
    if (longer.slice(-k) === shorter.slice(0, k)) return true
  }
  return false
}

/** 相似度分档：高/中/低，决定卡片徽标配色 */
export function simLevel(similarity) {
  const percent = (Number(similarity) || 0) * 100
  if (percent >= 70) return 'high'
  if (percent >= 40) return 'mid'
  return 'low'
}

export function simPercent(similarity) {
  return `${((Number(similarity) || 0) * 100).toFixed(1)}%`
}

/** 历史消息里的 citations 可能是 JSON 字符串，这里统一成数组 */
export function parseCitations(raw) {
  if (!raw) return []
  let list = raw
  if (typeof raw === 'string') {
    try {
      list = JSON.parse(raw)
    } catch {
      return []
    }
  }
  if (!Array.isArray(list)) return []
  return list.map((item, index) => normalizeCitation(item, index))
}

/** 后端字段是 documentId/title/content/similarity，统一补齐成卡片要用的形状 */
export function normalizeCitation(item, index = 0) {
  const citation = item || {}
  return {
    index: index + 1,
    documentId: citation.documentId ?? citation.docId ?? null,
    documentTitle: citation.documentTitle || citation.title || '未知文档',
    content: citation.content || '',
    // chunkId 用于跳回命中片段：实时 SSE 由后端直接序列化 Citation record（带 chunkId），
    // 历史消息来自 chat_message.citations（后端 toCitationsJson 也已补上 chunkId）
    chunkId: citation.chunkId ?? null,
    chunkIds: Array.isArray(citation.chunkIds) ? citation.chunkIds.slice() : [],
    similarity: Number(citation.similarity) || 0,
  }
}

/**
 * 同文档内合并重叠片段 + 去重
 *
 * 合并后：正文取更完整的一份、相似度取最大、chunkIds 汇总，
 * 再按相似度每文档只留最好的一张（避免同一份文档刷屏）。
 */
export function mergeAdjacentCitations(citations, { limit = 3 } = {}) {
  if (!Array.isArray(citations) || !citations.length) return []

  const byDoc = new Map()
  citations.map((item, index) => normalizeCitation(item, index)).forEach((citation) => {
    const key = citation.documentId == null ? `x:${citation.documentTitle}` : String(citation.documentId)
    if (!byDoc.has(key)) byDoc.set(key, [])
    byDoc.get(key).push(citation)
  })

  const merged = []
  byDoc.forEach((items) => {
    const used = new Array(items.length).fill(false)
    for (let i = 0; i < items.length; i += 1) {
      if (used[i]) continue
      const base = { ...items[i] }
      base.chunkIds = items[i].chunkId != null ? [items[i].chunkId] : []
      used[i] = true

      for (let j = i + 1; j < items.length; j += 1) {
        if (used[j]) continue
        if (!contentsOverlap(base.content, items[j].content)) continue
        const candidate = items[j]
        if ((candidate.content || '').length > (base.content || '').length) {
          base.content = candidate.content
        }
        if (candidate.chunkId != null && !base.chunkIds.includes(candidate.chunkId)) {
          base.chunkIds.push(candidate.chunkId)
        }
        base.similarity = Math.max(Number(base.similarity) || 0, Number(candidate.similarity) || 0)
        used[j] = true
      }
      merged.push(base)
    }
  })

  // 每文档留相似度最高的一张，再整体按相似度倒序，最多 limit 张
  const bestByDoc = new Map()
  merged.forEach((citation) => {
    const key = citation.documentId == null ? `x:${citation.documentTitle}` : String(citation.documentId)
    const prev = bestByDoc.get(key)
    if (!prev || citation.similarity > prev.similarity) bestByDoc.set(key, citation)
  })

  return Array.from(bestByDoc.values())
    .sort((a, b) => b.similarity - a.similarity)
    .slice(0, limit)
    .map((citation, index) => ({ ...citation, index: index + 1 }))
}

/** 低分线索：全是低相似度 → 视为未命中，需要给用户双出口 */
export function isLowConfidence(citations) {
  if (!Array.isArray(citations) || !citations.length) return false
  return citations.every((item) => (Number(item?.similarity) || 0) * 100 < 40)
}
