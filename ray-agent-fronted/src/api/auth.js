import { api, http } from './http'

/**
 * 认证相关接口（C 方案：全部 JSON body，密码不进 URL）
 */
export const authApi = {
  /** 图形验证码：{ captchaId, image(dataURI) } */
  captcha: () => api.post('/auth/captcha'),

  /**
   * 登录
   * @param {string} account 邮箱或用户名（后端按是否含 @ 分流）
   * @returns {userId, username, email, role, token, expiresIn}
   */
  login: ({ account, password, captchaId, captchaCode, rememberMe }) =>
    api.post('/auth/login', { account, password, captchaId, captchaCode, rememberMe }),

  logout: () => api.post('/auth/logout'),

  sendRegisterCode: (email) => api.post('/auth/register/code', { email }),

  register: ({ username, email, password, code }) =>
    api.post('/auth/register', { username, email, password, code }),

  sendResetCode: (email) => api.post('/auth/forgot/code', { email }),

  resetPassword: ({ email, code, password }) =>
    api.post('/auth/forgot/reset', { email, code, password }),

  me: () => api.get('/auth/me'),

  /** ── 账号资料（/api/account/**，受登录拦截器保护） ── */

  /** 当前用户资料（含昵称 / 头像） */
  profile: () => api.get('/account/profile'),

  /** 更新昵称 / 头像（null 字段表示不改） */
  updateProfile: ({ nickname, avatar }) => api.post('/account/profile', { nickname, avatar }),

  uploadAvatar(file) {
    const body = new FormData()
    body.append('file', file)
    return api.post('/account/avatar', body)
  },
  selectAvatarPreset: id => api.put('/account/avatar', { id }),
  async avatar(id) {
    const blob = await http.get(`/account/avatar/${encodeURIComponent(id)}`, {responseType:'blob'})
    if (!blob.type?.startsWith('image/')) throw new Error('用户头像暂时无法加载')
    return blob
  },

  /** 给新邮箱发送换绑验证码 */
  sendEmailChangeCode: (email) => api.post('/account/email/code', { email }),

  /** 校验验证码并完成换绑 */
  changeEmail: ({ email, code }) => api.post('/account/email/change', { email, code }),

  /** 已登录用户修改自身密码（校验当前密码 + 新密码策略） */
  changePassword: ({ currentPassword, newPassword }) =>
    api.post('/account/password', { currentPassword, newPassword }),

  /** ── 模型服务（BYOK：用户自带对话模型 url/key/模型名） ── */

  /** 当前配置（key 只回脱敏值） */
  llmConfig: () => api.get('/account/llm'),

  /** 保存配置：apiKey 留空沿用已存 key；reset=true 清空三项 */
  saveLlmConfig: ({ baseUrl, apiKey, model, reset = false }) =>
    api.post('/account/llm', { baseUrl, apiKey, model, reset }),

  /** 测试连通性：apiKey 留空时后端用已存 key */
  testLlmConfig: ({ baseUrl, apiKey, model }) =>
    api.post('/account/llm/test', { baseUrl, apiKey, model }),

  /** 拉取该服务可用的模型列表（key 留空时后端用已存 key） */
  llmModels: ({ baseUrl, apiKey }) =>
    api.post('/account/llm/models', { baseUrl, apiKey }),
}
