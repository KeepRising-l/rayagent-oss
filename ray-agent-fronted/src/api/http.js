import axios from 'axios'

import { toast } from '@/composables/useToast'

/** 令牌存储键：勾选"记住我"放 localStorage，否则放 sessionStorage */
export const TOKEN_KEY = 'ray.token'
const LOCAL_USER_KEY = 'ray.user'

/**
 * 业务异常：后端统一 Result（{code,message,data}），HTTP 可能仍是 200
 */
export class ApiError extends Error {
  constructor(message, code, data) {
    super(message)
    this.name = 'ApiError'
    this.code = code
    this.data = data || null
  }
}

export function readToken() {
  return localStorage.getItem(TOKEN_KEY) || sessionStorage.getItem(TOKEN_KEY) || ''
}

export function writeToken(token, remember) {
  clearToken()
  if (!token) return
  if (remember) {
    localStorage.setItem(TOKEN_KEY, token)
  } else {
    sessionStorage.setItem(TOKEN_KEY, token)
  }
}

export function clearToken() {
  localStorage.removeItem(TOKEN_KEY)
  sessionStorage.removeItem(TOKEN_KEY)
  localStorage.removeItem(LOCAL_USER_KEY)
}

/** 401 回调：由 auth store 注入，避免 api 层直接依赖 store 造成循环引用 */
let unauthorizedHandler = null
export function onUnauthorized(handler) {
  unauthorizedHandler = handler
}

export const http = axios.create({
  baseURL: '/api',
  timeout: 30000,
})

http.interceptors.request.use((config) => {
  const token = readToken()
  if (token) {
    config.headers['X-User-Token'] = token
  }
  return config
})

http.interceptors.response.use(
  (response) => {
    const payload = response.data
    if (payload && typeof payload === 'object' && 'code' in payload) {
      if (payload.code === 200) {
        return payload
      }
      // 项目约定「业务失败码在 Result.code，HTTP 仍 200」，所以这里的 401
      // 和拦截器返回的 HTTP 401 是同一件事，必须一起走登出流程
      if (payload.code === 401 && unauthorizedHandler) {
        unauthorizedHandler(payload.message)
      }
      throw new ApiError(payload.message || '请求失败', payload.code, payload.data)
    }
    return payload
  },
  (error) => {
    const status = error.response?.status
    const payload = error.response?.data
    const code = payload?.code ?? status
    const message = payload?.message || (error.code === 'ECONNABORTED' ? '请求超时，请重试' : '网络异常，请稍后重试')

    if (status === 401) {
      if (unauthorizedHandler) {
        unauthorizedHandler(message)
      } else {
        toast.warning(message)
      }
    } else if (status === 403) {
      toast.error(message || '没有访问权限')
    }
    return Promise.reject(new ApiError(message, code, payload?.data))
  },
)

/** 便捷方法：只取 data 字段 */
export const api = {
  get: (url, config) => http.get(url, config).then((r) => r.data),
  post: (url, body, config) => http.post(url, body, config).then((r) => r.data),
  put: (url, body, config) => http.put(url, body, config).then((r) => r.data),
  patch: (url, body, config) => http.patch(url, body, config).then((r) => r.data),
  delete: (url, config) => http.delete(url, config).then((r) => r.data),
}

export default http
