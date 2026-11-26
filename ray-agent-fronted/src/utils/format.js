/**
 * 展示层格式化工具
 *
 * 从旧 static/index.html 的 fmtTime / fmtNum 平移过来：管理端三张表都要用，
 * 抽出来放 utils 避免在多个组件里各写一份，保证全站数字/时间口径一致。
 */

/** 时间戳（毫秒）或可被 Date 解析的字符串 → 本地时间；空值统一显示破折号，避免表格出现 "Invalid Date" */
export function fmtTime(value) {
  if (value === null || value === undefined || value === '') return '—'
  try {
    const date = new Date(value)
    if (Number.isNaN(date.getTime())) return String(value)
    return date.toLocaleString('zh-CN', { hour12: false })
  } catch {
    return String(value)
  }
}

/** 千分位数字；非数字原样返回，保证后端换字段类型时表格不炸 */
export function fmtNum(value) {
  if (value === null || value === undefined || value === '') return '—'
  const num = Number(value)
  return Number.isFinite(num) ? num.toLocaleString('zh-CN') : String(value)
}

/** 只取日期部分（用量按日趋势的 x 轴标签，完整时间戳在这里没有意义） */
export function fmtDay(value) {
  if (!value) return '—'
  const text = String(value)
  const matched = text.match(/^\d{4}-\d{2}-\d{2}/)
  return matched ? matched[0] : fmtTime(value)
}
