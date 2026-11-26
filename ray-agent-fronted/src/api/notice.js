import { api } from './http'

/**
 * 公告 / 反馈接口（右上角铃铛）
 *
 * 字段以后端 AnnouncementController / FeedbackController 为准。
 * 发布公告仍走 adminApi.saveAnnouncement（/api/admin/announcements），
 * 这里不重复声明写接口。
 */
export const noticeApi = {
  /** 已发布公告列表，每项带 viewed 标记（最新在前） */
  list: () => api.get('/announcements'),

  /** 未读数 → { count }；红点只依赖它，不必拉全量列表 */
  unreadCount: () => api.get('/announcements/unread-count'),

  /** 标记某条公告已读 */
  markViewed: (id) => api.post(`/announcements/${id}/view`),

  /** 提交建议 / BUG 反馈，body: { type, content } */
  submitFeedback: ({ type = 'SUGGESTION', content = '' } = {}) =>
    api.post('/feedback', { type, content }),

  /** 查询当前用户的历史反馈与管理员处理回复 */
  myFeedbacks: () => api.get('/feedback/my'),
}
