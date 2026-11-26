import { api } from './http'

/**
 * 知识库接口（KbController → /api/kb）
 *
 * 只声明路径与参数，不做业务判断：业务编排在 stores/kb.js，
 * 失败由 http.js 拦截器统一抛 ApiError。
 *
 * userId 由后端 UserIdEnforcingFilter 按令牌改写，这里照常带上，令牌缺失时后端也有默认值。
 */
export const kbApi = {
  /**
   * 上传文档（multipart）
   *
   * 后端 @RequestParam("file"/"userId"/"tag"/"overwrite")，overwrite 是布尔字符串。
   * onUploadProgress 交给调用方决定是否展示进度（后端入参是 MultipartFile，无法真流式）。
   */
  upload: ({ file, userId, tag, overwrite = false }, config = {}) => {
    const form = new FormData()
    form.append('file', file)
    form.append('userId', String(userId))
    // 空标签后端会回落成文件名，因此空值不传，避免多一个空串
    if (tag) form.append('tag', tag)
    form.append('overwrite', String(overwrite))
    return api.post('/kb/upload', form, config)
  },

  /** 文档分页列表 → PageResult：{ current, size, total, pages, records[] } */
  list: (userId, { page = 1, size = 50, keyword = '', sortBy = 'created_at', order = 'desc' } = {}) =>
    api.get('/kb/documents', { params: { userId, page, size, keyword: keyword || undefined, sortBy, order } }),

  remove: (id, userId) => api.delete(`/kb/documents/${id}`, { params: { userId } }),
  restore: (id, userId) => api.patch(`/kb/documents/${id}/restore`, null, { params: { userId } }),

  task: (taskId, userId) => api.get(`/kb/ingestion-tasks/${taskId}`, { params: { userId } }),
  retryTask: (taskId, userId) => api.post(`/kb/ingestion-tasks/${taskId}/retry`, null, { params: { userId } }),

  /** 分片内容 → { documentId, title, fileName, tag, chunks: [{ chunkId, chunkIndex, content }] } */
  chunks: (id, userId) => api.get(`/kb/documents/${id}/chunks`, { params: { userId } }),

  /** 改标签（JSON body，不是 query） */
  updateTag: (id, userId, tag) => api.put(`/kb/documents/${id}/tag`, { tag }, { params: { userId } }),

  /** 更新文档标题、标签或重排序权重（docWeight: 0.5 ~ 2.0） */
  updateMeta: (id, userId, payload) => api.put(`/kb/documents/${id}/meta`, payload, { params: { userId } }),

  /** 获取文档完整提取文本 */
  fullText: (id, userId) => api.get(`/kb/documents/${id}/full-text`, { params: { userId } }),

  /** 标签列表 → [{ tag, group }]，group 缺省等于 tag */
  tags: (userId) => api.get('/kb/tags', { params: { userId } }),

  /** 别名合并：names 全部归入 group（作用域按组生效） */
  mergeTags: (userId, group, names) => api.post('/kb/tags/merge', { group, names }, { params: { userId } }),
}
