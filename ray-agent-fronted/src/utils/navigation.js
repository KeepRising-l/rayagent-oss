// 只记住应用内页面，避免返回登录页或站外；刷新、直接打开链接时使用明确的兜底页。
const WORKSPACE_PATH = /^\/(?:chat(?:\/\d+)?|kb(?:\/\d+)?|settings|admin|interview\/report\/\d+)(?:[?#].*)?$/

export function rememberNavigation(trail, path) {
  if (!WORKSPACE_PATH.test(path)) return []
  const index = trail.lastIndexOf(path)
  return index >= 0 ? trail.slice(0, index + 1) : [...trail, path].slice(-20)
}

export function workspaceReturnTarget(trail, path, reportSessionId) {
  if (/^\/interview\/report\//.test(path)) {
    if (/^\d+$/.test(String(reportSessionId ?? ''))) return `/kb/${reportSessionId}`
    const previousKb = trail.slice(0, -1).findLast(item => /^\/kb(?:\/\d+)?(?:[?#].*)?$/.test(item))
    return previousKb || '/kb'
  }
  const index = trail.lastIndexOf(path)
  return index > 0 ? trail[index - 1] : '/chat'
}
