import { api } from './http'

/**
 * 管理端接口（仅 ADMIN 可访问）
 *
 * 字段以 ray-agent-trigger/.../http/AdminController.java 与 AdminUsageController.java 为准。
 * 这里只声明路径与参数，不做业务判断（鉴权失败由 http 拦截器抛 ApiError，code === 403）。
 */
export const adminApi = {
  /**
   * 用户分页列表 → { total, page, size, list[] }
   * 后端 listUsers 用 page/size 做了 LIMIT/OFFSET，page 从 1 开始。
   */
  users: ({ page = 1, size = 10, keyword = '', status = '' } = {}) =>
    api.get('/admin/users', { params: { page, size, keyword, status } }),

  /** 启用 / 禁用；status 只接受 ACTIVE | DISABLED，其它值后端返回 400 */
  setUserStatus: (id, status) => api.post(`/admin/users/${id}/status`, { status }),

  /** 角色设置；role 只接受 ADMIN | USER */
  setUserRole: (id, role) => api.post(`/admin/users/${id}/role`, { role }),

  /** 重置用户密码并吊销旧会话令牌 */
  resetUserPassword: (id, newPassword) => api.post(`/admin/users/${id}/reset-password`, { newPassword }),

  /** 解除登录失败锁定状态 */
  unlockUser: (id) => api.post(`/admin/users/${id}/unlock`),

  /** 公告列表（后端无分页，一次全量返回，最新在前） */
  announcements: () => api.get('/admin/announcements'),

  /** 新建（不带 id）或更新（带 id）；成功只回 { id, title, status }，列表需重新拉取 */
  saveAnnouncement: (payload) => api.post('/admin/announcements', payload),

  /** 删除公告 */
  deleteAnnouncement: (id) => api.delete(`/admin/announcements/${id}`),

  /** 用户反馈分页列表 → { total, page, size, list[] } */
  feedbacks: ({ page = 1, size = 10, type = '', status = '' } = {}) =>
    api.get('/admin/feedbacks', { params: { page, size, type, status } }),

  /** 更新反馈状态与可选答复备注：NEW | DONE */
  setFeedbackStatus: (id, status, reply) =>
    api.post(`/admin/feedbacks/${id}/status`, reply === undefined ? { status } : { status, reply }),

  /** 工具与系统级服务密钥配置视图 */
  getConfig: () => api.get('/admin/config'),

  /** 在线替换或重置指定服务配置（embedding | search | speech | llm） */
  updateServiceConfig: (service, payload) => api.post(`/admin/services/${service}`, payload),

  /** 测试指定服务连通性（embedding | search | speech | llm）；llm 支持直接带表单草稿探测 */
  testService: (service, payload) =>
    payload ? api.post(`/admin/services/${service}/test`, payload) : api.post(`/admin/services/${service}/test`),

  /** 拉取默认对话模型服务支持的模型列表 */
  fetchLlmModels: (payload) => api.post('/admin/services/llm/models', payload ?? {}),

  /** 启用 / 停用 Agent 工具（web_search | rag_search | memory_save） */
  updateToolStatus: (toolName, enabled) => api.post(`/admin/tools/${toolName}/status`, { enabled }),

  /** 一键重跑所有 FAILED 状态的知识库入库任务 */
  retryFailedKb: () => api.post('/admin/kb/retry-failed'),

  /**
   * 用量汇总：{ total_tokens, prompt_tokens, completion_tokens, call_count, active_users }
   * days 支持 1~90，按服务器自然日统计；1 为今天，默认 7。
   */
  usageSummary: (days = 7) => api.get('/admin/usage/summary', { params: { days } }),

  /** 按日聚合：[{ day:'YYYY-MM-DD', prompt_tokens, completion_tokens, total_tokens, call_count }] */
  usageDaily: (days = 7) => api.get('/admin/usage/daily', { params: { days } }),

  /** 用户排行：[{ user_id, prompt_tokens, completion_tokens, total_tokens, call_count }]，total_tokens 降序 */
  usageByUser: (days = 7) => api.get('/admin/usage/by-user', { params: { days } }),
}
