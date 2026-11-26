import { api, http } from './http'

export const assistantApi = {
  get: () => api.get('/account/assistant'),
  rename: name => api.put('/account/assistant', { name }),
  upload(file) {
    const body = new FormData()
    body.append('file', file)
    return api.post('/account/assistant/avatar', body, { timeout: 60000 })
  },
  resetAvatar: () => api.delete('/account/assistant/avatar'),
  async avatar(id) {
    const blob = await http.get(`/account/assistant/avatar/${encodeURIComponent(id)}`, { responseType: 'blob' })
    if (!blob.type?.startsWith('image/')) throw new Error('AI头像暂时无法读取，请重新上传')
    return blob
  },
}
