import { api } from './http'

export const wikiApi = {
  listPages: (params = {}) => api.get('/wiki/pages', { params }),
  getPage: (id) => api.get(`/wiki/pages/${id}`),
  patchPage: (id, body) => api.patch(`/wiki/pages/${id}`, body),
  deletePage: (id) => api.delete(`/wiki/pages/${id}`),

  listRevisions: (params = {}) => api.get('/wiki/revisions', { params }),
  applyRevision: (id) => api.post(`/wiki/revisions/${id}/apply`),
  rollbackRevision: (id) => api.post(`/wiki/revisions/${id}/rollback`),

  listGaps: (params = {}) => api.get('/wiki/gaps', { params }),
  resolveGap: (id, body) => api.post(`/wiki/gaps/${id}/resolve`, body),

  runLint: () => api.post('/wiki/lint'),

  triggerReview: () => api.post('/evolution/review/trigger'),
  listTasks: (limit = 15) => api.get('/evolution/tasks', { params: { limit } }),
  getBudget: () => api.get('/evolution/budget'),

  getDailyReport: (date) => api.get('/reports/daily', { params: date ? { date } : {} }),
  listRecentReports: (limit = 14) => api.get('/reports/recent', { params: { limit } }),
}
