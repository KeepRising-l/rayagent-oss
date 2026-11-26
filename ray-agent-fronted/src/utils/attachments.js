export const ATTACHMENT_ACCEPT = '.pdf,.doc,.docx,.txt,.md,.markdown,.png,.jpg,.jpeg,.webp,.gif'
export const MAX_ATTACHMENTS = 5
export const MAX_ATTACHMENT_BYTES = 10 * 1024 * 1024
export const DEFAULT_ATTACHMENT_QUESTION = '请阅读上传的附件；如果包含题目，请逐题给出答案和解题过程。'

let uploadSequence = 0

// 仅用于本页上传草稿的标识；服务端会返回真正的附件ID。
// 普通HTTP站点没有crypto.randomUUID，不能用它阻断文件选择后的上传。
export function createUploadDraftId() {
  return `upload-${Date.now().toString(36)}-${(++uploadSequence).toString(36)}`
}

export function parseAttachments(value) {
  try {
    const list = typeof value === 'string' ? JSON.parse(value) : value
    return Array.isArray(list) ? list.filter(item => item && typeof item.id === 'string' && typeof item.name === 'string') : []
  } catch { return [] }
}

export function attachmentError(file) {
  if (!file.size || file.size > MAX_ATTACHMENT_BYTES) return '文件不能为空，且每个文件不能超过10MB'
  if (!/\.(pdf|docx?|txt|md|markdown|png|jpe?g|webp|gif)$/i.test(file.name)) return '支持 PDF、Word、TXT、Markdown 和 PNG/JPEG/WebP/GIF 图片'
  return ''
}

export function attachmentQuestion(text, files) {
  return String(text || '').trim() || (files.length ? DEFAULT_ATTACHMENT_QUESTION : '')
}
