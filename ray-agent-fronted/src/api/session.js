import { api } from './http'

/**
 * 会话相关接口（SessionController → /api/sessions）
 *
 * 这一层只声明路径与参数，不做任何业务判断：
 * toast、本地列表增删、路由跳转统统留给 stores/session.js，
 * 这样对话流 / 面试等模块也能直接复用同一份路径定义。
 *
 * userId 说明：后端 UserIdEnforcingFilter 会按令牌把它强制归位，
 * 带上自己的 userId 只是为了对齐 controller 上的 @RequestParam 默认值，传错也不会越权。
 */
export const sessionApi = {
  /**
   * 会话列表
   * @param {number} [userId] 令牌所属用户
   * @param {'ACTIVE'|'ARCHIVED'|'all'} [status] 状态筛选；不传 = 后端返回全量（含归档）
   */
  list: (userId, status) => api.get('/sessions', { params: { userId, ...(status ? { status } : {}) } }),

  /** 历史消息（含引用 JSON 字符串，由对话流模块自行解析渲染） */
  messages: (id, userId) => api.get(`/sessions/${id}/messages`, { params: { userId } }),

  /** 新建会话：{ userId, mode: 'agent'|'kb'|'interview', title?, scopeTag? } */
  create: (payload) => api.post('/sessions', payload),

  /** 归档：数据不删除，仅移入"已归档" */
  archive: (id, userId) => api.post(`/sessions/${id}/archive`, null, { params: { userId } }),

  /** 取消归档：恢复至"进行中" */
  unarchive: (id, userId) => api.post(`/sessions/${id}/unarchive`, null, { params: { userId } }),

  /** 重命名会话标题 */
  rename: (id, title, userId) => api.patch(`/sessions/${id}`, { title }, { params: { userId } }),

  /** 删除：会话与消息一起不可见，不可恢复 */
  remove: (id, userId) => api.delete(`/sessions/${id}`, { params: { userId } }),
}

export default sessionApi
