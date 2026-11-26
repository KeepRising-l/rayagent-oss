import { api, http } from './http'

export const attachmentApi = {
  upload(file, signal) {
    const form = new FormData()
    form.append('file', file)
    return api.post('/chat/attachments', form, { signal, timeout: 120000 })
  },
  // Blob不经过api.get的Result.data抽取；鉴权头仍由http统一添加。
  async content(id) {
    const blob = await http.get(`/chat/attachments/${encodeURIComponent(id)}`, { responseType: 'blob' })
    if (blob.type?.includes('application/json')) {
      let message = '附件不可用，请重新上传'
      try { message = JSON.parse(await blob.text()).message || message } catch { /* 保留默认提示。 */ }
      throw new Error(message)
    }
    return blob
  },
}
