/**
 * 预设头像：渐变色块 + 首字母
 *
 * 预设只存id（a1..a8），自定义头像存custom:UUID，图片从登录接口读取。
 * 渐变定义只在前端这一处——
 * 以后想换配色改这里就行，不用动库也不用动后端。
 * 后端 UserAvatarService.ALLOWED_PRESETS 与这里的 id 列表保持一致。
 */
export const AVATAR_PRESETS = [
  { id: 'a1', name: '杏桃', css: 'linear-gradient(135deg, #f7d9b8, #efb68c)' },
  { id: 'a2', name: '天青', css: 'linear-gradient(135deg, #c7ddfa, #a5c4f0)' },
  { id: 'a3', name: '薄荷', css: 'linear-gradient(135deg, #c9ecd8, #a3dcc0)' },
  { id: 'a4', name: '藕荷', css: 'linear-gradient(135deg, #e3d4f7, #c8b3ec)' },
  { id: 'a5', name: '蔷薇', css: 'linear-gradient(135deg, #f9d8e5, #f0b6cd)' },
  { id: 'a6', name: '砂糖', css: 'linear-gradient(135deg, #f4e3d0, #e8cdb4)' },
  { id: 'a7', name: '青瓷', css: 'linear-gradient(135deg, #cfe8e4, #a9d3cd)' },
  { id: 'a8', name: '月白', css: 'linear-gradient(135deg, #e6e9f2, #ccd3e4)' },
]

const PRESET_MAP = new Map(AVATAR_PRESETS.map((preset) => [preset.id, preset]))

/** 按 id 取预设；无效 id（含空）返回 null，调用方回退默认样式 */
export function avatarPreset(id) {
  return PRESET_MAP.get(id) || null
}

export function customAvatarId(value) {
  return typeof value === 'string' && /^custom:[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/.test(value)
    ? value.slice(7) : ''
}
