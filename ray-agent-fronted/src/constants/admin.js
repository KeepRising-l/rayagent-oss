export const ADMIN_SECTIONS = [
  { id: 'users', label: '用户管理', icon: 'users' },
  { id: 'config', label: '工具与服务配置', icon: 'cpu' },
  { id: 'announcements', label: '公告管理', icon: 'megaphone' },
  { id: 'feedbacks', label: '用户反馈', icon: 'bell' },
  { id: 'usage', label: '用量看板', icon: 'chart' },
]

export function adminSection(tab) {
  return ADMIN_SECTIONS.find(section => section.id === tab) || ADMIN_SECTIONS[0]
}
