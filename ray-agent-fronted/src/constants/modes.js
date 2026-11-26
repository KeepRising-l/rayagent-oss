/**
 * 应用模式定义（唯一真源）
 *
 * 顶栏的回答模式。自动识别与智能问答共用 /chat 和 AGENT 会话，
 * 请求的 mode 分别为 auto、agent；知识库问答使用 /kb 和 KB 会话。
 *
 * ⚠️ 「模拟面试」不在这个列表里 —— 它不是模式，而是知识库模式下的一个应用场景
 * （作用域锁定单篇文档 + 会话的 applicationType=interview）。
 * 面试的入口在知识库模式的侧边栏（见 AppSidebar），对话复用 /kb/:sessionId 聊天页。
 */
export const MODES = [
  {
    id: 'auto',
    label: '自动识别',
    icon: 'sparkles',
    hint: '普通回答、联网或知识库',
    routeName: 'chat',
    chatMode: 'auto',
  },
  {
    id: 'agent',
    label: '智能问答',
    /** RayIcon 语义名（不再用 emoji：不同系统字体下 emoji 长相不一，界面精细度不可控） */
    icon: 'cpu',
    /** 右上角按钮/下拉里的副标题，讲清这个模式在做什么 */
    hint: '联网检索后回答',
    routeName: 'chat',
    /** 传给后端 /api/chat/stream 的 mode，也是 sys 侧会话的 mode 字段 */
    chatMode: 'agent',
  },
  {
    id: 'kb',
    label: '知识库问答',
    icon: 'book',
    hint: '只检索你自己的文档',
    routeName: 'kb',
    chatMode: 'kb',
  },
]

/** 路由对应的会话类型；自动识别仍使用 agent 会话。 */
export function modeByRouteName(name) {
  return MODES.find((mode) => mode.routeName === name && mode.id !== 'auto') || null
}
