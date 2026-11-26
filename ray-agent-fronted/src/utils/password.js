/**
 * 密码强度规则 —— 与后端 cn.ray.domain.identity.service.PasswordPolicy 一一对应
 *
 * 后端是唯一权威（会在接口层再校验一次），这里只为即时反馈，
 * 规则改动必须两边同步，否则会出现"前端通过、后端拒绝"的割裂体验。
 */
export const PASSWORD_MIN = 8
export const PASSWORD_MAX = 32

const WEAK_PASSWORDS = new Set([
  '12345678', '123456789', '1234567890', 'password', 'password1', 'password123',
  'qwerty123', 'abc12345', 'admin123', 'iloveyou', '11111111', '88888888',
  'a1234567', 'test1234', 'rayagent',
])

/**
 * 校验密码，返回第一条不合规原因；合规返回空字符串
 */
export function validatePassword(password) {
  if (!password) return '请输入密码'
  if (password.length < PASSWORD_MIN) return `密码至少 ${PASSWORD_MIN} 位`
  if (password.length > PASSWORD_MAX) return `密码最多 ${PASSWORD_MAX} 位`
  if (password !== password.trim()) return '密码首尾不能包含空格'
  const hasLetter = /[A-Za-z]/.test(password)
  const hasDigit = /\d/.test(password)
  if (!hasLetter || !hasDigit) return '密码需同时包含字母和数字'
  if (WEAK_PASSWORDS.has(password.toLowerCase())) return '密码过于常见，请更换更复杂的密码'
  return ''
}

/**
 * 强度分 0~4，配合强度条展示
 */
export function passwordStrength(password) {
  if (!password || password.length < PASSWORD_MIN) return 0
  let score = 1
  const hasLetter = /[A-Za-z]/.test(password)
  const hasDigit = /\d/.test(password)
  const hasSymbol = /[^A-Za-z0-9]/.test(password)
  const hasUpper = /[A-Z]/.test(password)
  if (hasLetter && hasDigit) score += 1
  if (hasSymbol) score += 1
  if (hasUpper && password.length >= 12) score += 1
  if (WEAK_PASSWORDS.has(password.toLowerCase())) return 1
  return Math.min(score, 4)
}

export const STRENGTH_LABELS = ['太短', '弱', '一般', '较强', '很强']

/** 邮箱格式（与后端 contains("@") 的宽松校验相比更严，仅用于即时反馈） */
export function isValidEmail(email) {
  return /^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(String(email || '').trim())
}
