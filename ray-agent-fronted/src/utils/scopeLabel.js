/**
 * 检索作用域的展示文案
 *
 * "document:{id}" 是单文档作用域的内部哨兵串（模拟面试 / 精读单篇用），
 * 它不是用户可读的领域标签 —— 直接渲染成「检索范围：document:5」既难懂又像出了 bug。
 * 判断逻辑与后端 ChatController 的 DOCUMENT_SCOPE_PREFIX 保持一致。
 */
const DOCUMENT_SCOPE_PREFIX = 'document:'

/** 该作用域是否为单文档作用域（面试/精读） */
export function isDocumentScope(scopeTag) {
  return String(scopeTag || '').startsWith(DOCUMENT_SCOPE_PREFIX)
}

/** 作用域 → 用户可读文案 */
export function scopeLabel(scopeTag) {
  const tag = String(scopeTag || '')
  if (!tag || tag === 'ALL') return '全库'
  if (isDocumentScope(tag)) return '单篇文档'
  return tag
}
