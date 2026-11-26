<script setup>
/**
 * 线性 SVG 图标（统一图标出口）
 *
 * 为什么收成一个组件而不是各文件内联 SVG：
 *  1. emoji 在不同系统/字体下长相与基线都不一样（Windows 是彩色 emoji，Linux 可能是黑白字形），
 *     界面精细度直接取决于客户端字体——这是上一版"不够干净"的主要来源；
 *  2. 图标语义（search / close / shield…）集中成一张表，换风格只改一处；
 *  3. 全部走 currentColor + 统一 stroke 规格（1.75 / round），自动跟随文字颜色与深浅色主题。
 *
 * 用法：<RayIcon name="search" />、<RayIcon name="close" :size="14" />
 * 装饰性图标默认 aria-hidden；需要被读屏表达时传 label。
 */
const props = defineProps({
  name: { type: String, required: true },
  size: { type: [Number, String], default: 16 },
  /** 传了就表示这是有语义的图标（不再是纯装饰），会带上 role/aria-label */
  label: { type: String, default: '' },
  strokeWidth: { type: [Number, String], default: 1.75 },
})

/**
 * 图标表：键是语义名，值是 SVG 内容（24×24 视窗，只画线条，不填色）
 *
 * 风格约定：只用 stroke、round 端点、不超出 24×24 视窗、
 * 视觉重量与其它图标接近（避免有的显得"胖"有的"瘦"）。
 */
const ICONS = {
  graph: '<circle cx="5" cy="6" r="3"/><circle cx="19" cy="7" r="3"/><circle cx="12" cy="19" r="3"/><path d="m8 6 8 1M7 9l4 7m6-6-4 6"/>',
  smile: '<circle cx="12" cy="12" r="9"/><path d="M8 14s1.5 3 4 3 4-3 4-3"/><path d="M8.5 8.5h.01M15.5 8.5h.01"/>',
  // ── 基础操作 ──
  menu: '<path d="M3 6h18M3 12h18M3 18h18"/>',
  search: '<circle cx="11" cy="11" r="7"/><path d="M20.5 20.5 16.7 16.7"/>',
  close: '<path d="M6 6l12 12M18 6 6 18"/>',
  plus: '<path d="M12 5v14M5 12h14"/>',
  minus: '<path d="M5 12h14"/>',
  check: '<path d="m5 13 4 4L19 7"/>',
  circle: '<circle cx="12" cy="12" r="8"/>',
  alert: '<path d="M10.3 3.9 1.8 18a2 2 0 0 0 1.7 3h17a2 2 0 0 0 1.7-3L13.7 3.9a2 2 0 0 0-3.4 0Z"/><path d="M12 9v4.5M12 17h.01"/>',
  info: '<circle cx="12" cy="12" r="9"/><path d="M12 11v5M12 8h.01"/>',
  ban: '<circle cx="12" cy="12" r="9"/><path d="m6 6 12 12"/>',
  bell: '<path d="M3.262 15.326A1 1 0 0 0 4 17h16a1 1 0 0 0 .74-1.673C19.41 13.956 18 12.499 18 8A6 6 0 0 0 6 8c0 4.499-1.411 5.956-2.738 7.326"/><path d="M10.268 21a2 2 0 0 0 3.464 0"/>',

  // ── 方向 ──
  'chevron-down': '<path d="m6 9 6 6 6-6"/>',
  'chevron-up': '<path d="m6 15 6-6 6 6"/>',
  'chevron-left': '<path d="m15 6-6 6 6 6"/>',
  'chevron-right': '<path d="m9 6 6 6-6 6"/>',
  'arrow-down': '<path d="M12 5v14"/><path d="m6 13 6 6 6-6"/>',
  'arrow-left': '<path d="M19 12H5"/><path d="m11 6-6 6 6 6"/>',
  'arrow-right': '<path d="M5 12h14"/><path d="m13 6 6 6-6 6"/>',
  send: '<path d="m21 3-9 18-2.5-7L2.5 11 21 3Z"/><path d="M21 3 9.5 14"/>',
  stop: '<rect x="6.5" y="6.5" width="11" height="11" rx="2" fill="currentColor" stroke="none"/>',

  // ── 外观 ──
  sun: '<circle cx="12" cy="12" r="4"/><path d="M12 2v2M12 20v2M2 12h2M20 12h2M4.9 4.9l1.4 1.4M17.7 17.7l1.4 1.4M19.1 4.9l-1.4 1.4M6.3 17.7l-1.4 1.4"/>',
  moon: '<path d="M21 12.8A9 9 0 1 1 11.2 3a7 7 0 0 0 9.8 9.8Z"/>',
  play: '<path d="M7 4.5v15l12-7.5-12-7.5Z"/>',
  square: '<rect x="5" y="5" width="14" height="14" rx="2.5"/>',
  sparkles: '<path d="M12 3l1.8 4.7L18.5 9.5 13.8 11.3 12 16l-1.8-4.7L5.5 9.5l4.7-1.8L12 3Z"/><path d="M18.5 15.5l.8 2 2 .8-2 .8-.8 2-.8-2-2-.8 2-.8.8-2Z"/>',

  // ── 账号与设置 ──
  settings: '<path d="M4 6h9M17 6h3M4 12h3M11 12h9M4 18h8M16 18h4"/><circle cx="15" cy="6" r="2"/><circle cx="9" cy="12" r="2"/><circle cx="14" cy="18" r="2"/>',
  shield: '<path d="M12 3 5 6v5.5c0 4.6 3 7.7 7 9.5 4-1.8 7-4.9 7-9.5V6l-7-3Z"/><path d="m9 12 2 2 4-4"/>',
  power: '<path d="M12 3v9"/><path d="M6.6 6.6a9 9 0 1 0 10.8 0"/>',

  // ── 会话与文档 ──
  edit: '<path d="M12 20h9"/><path d="M16.5 3.5a2.12 2.12 0 0 1 3 3L7 19l-4 1 1-4Z"/>',
  copy: '<rect x="9" y="9" width="13" height="13" rx="2"/><path d="M5 15H4a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2h9a2 2 0 0 1 2 2v1"/>',
  archive: '<rect x="3" y="4" width="18" height="4.5" rx="1.2"/><path d="M5 8.5V19a1.5 1.5 0 0 0 1.5 1.5h11A1.5 1.5 0 0 0 19 19V8.5"/><path d="M10 12.5h4"/>',
  trash: '<path d="M4 7h16M9.5 4h5M6.5 7l1 12.5A1.5 1.5 0 0 0 9 21h6a1.5 1.5 0 0 0 1.5-1.5L17 7"/><path d="M10 11v6M14 11v6"/>',
  'file-text': '<path d="M14 3H7a2 2 0 0 0-2 2v14a2 2 0 0 0 2 2h10a2 2 0 0 0 2-2V8l-5-5Z"/><path d="M14 3v5h5"/><path d="M9 13h6M9 17h4"/>',
  'file-plus': '<path d="M14 3H7a2 2 0 0 0-2 2v14a2 2 0 0 0 2 2h10a2 2 0 0 0 2-2V8l-5-5Z"/><path d="M14 3v5h5"/><path d="M12 12v6M9 15h6"/>',
  upload: '<path d="M12 16.5V4"/><path d="m7 9 5-5 5 5"/><path d="M4 16v3a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2v-3"/>',
  download: '<path d="M12 4v12.5"/><path d="m7 11.5 5 5 5-5"/><path d="M4 19h16"/>',
  paperclip: '<path d="M20 11.5 12.3 19.2a5 5 0 0 1-7-7l8-8a3.5 3.5 0 0 1 5 5l-8 8a2 2 0 0 1-3-3l7-7"/>',
  image: '<rect x="3" y="3" width="18" height="18" rx="3"/><circle cx="8" cy="8" r="1.5"/><path d="m21 15-5-5L5 21"/>',
  book: '<path d="M4 5.5A2.5 2.5 0 0 1 6.5 3H19v15H6.5A2.5 2.5 0 0 0 4 20.5V5.5Z"/><path d="M7.5 7.5h7"/>',
  'book-plus': '<path d="M4 5.5A2.5 2.5 0 0 1 6.5 3H19v15H6.5A2.5 2.5 0 0 0 4 20.5V5.5Z"/><path d="M12 7v6M9 10h6"/>',
  tag: '<path d="M3 12.5V5a2 2 0 0 1 2-2h7.5L21 11.5 12.5 20 3 12.5Z"/><circle cx="8" cy="8" r="1.4"/>',
  folder: '<path d="M3 7a2 2 0 0 1 2-2h4l2 2.5h8a2 2 0 0 1 2 2V18a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V7Z"/>',
  box: '<path d="M4 8.5h16V19a1.5 1.5 0 0 1-1.5 1.5h-13A1.5 1.5 0 0 1 4 19V8.5Z"/><path d="m4 8.5 2-4.5h12l2 4.5"/><path d="M10 12.5h4"/>',
  refresh: '<path d="M20.5 12a8.5 8.5 0 1 1-2.6-6.1"/><path d="M20.5 4v5.2h-5.2"/>',

  // ── 模式 ──
  cpu: '<rect x="6" y="6" width="12" height="12" rx="2"/><path d="M10 2.5v3.5M14 2.5v3.5M10 18v3.5M14 18v3.5M2.5 10H6M2.5 14H6M18 10h3.5M18 14h3.5"/>',
  globe: '<circle cx="12" cy="12" r="9"/><path d="M3 12h18"/><path d="M12 3c2.4 2.6 3.7 5.6 3.7 9S14.4 18.4 12 21c-2.4-2.6-3.7-5.6-3.7-9S9.6 5.6 12 3Z"/>',
  graduation: '<path d="m2 9 10-4 10 4-10 4L2 9Z"/><path d="M6 11.2V16c0 1.7 2.7 3 6 3s6-1.3 6-3v-4.8"/>',
  mic: '<rect x="9" y="3" width="6" height="11" rx="3"/><path d="M5 11a7 7 0 0 0 14 0"/><path d="M12 18v3"/>',
  volume: '<path d="M11 5 6 9H3v6h3l5 4V5Z"/><path d="M15.5 8.5a5 5 0 0 1 0 7"/><path d="M18.5 5.5a9 9 0 0 1 0 13"/>',

  // ── 管理端 ──
  users: '<circle cx="9" cy="8" r="3.2"/><path d="M3 20c0-3.3 2.7-5.6 6-5.6s6 2.3 6 5.6"/><path d="M16 5.4a3 3 0 0 1 0 5.4M17.6 14.8c1.9.9 3.4 2.6 3.4 5.2"/>',
  megaphone: '<path d="M4 10.5v3a1 1 0 0 0 1 1h2.2l7 4.2V5.3l-7 4.2H5a1 1 0 0 0-1 1Z"/><path d="M17.5 9.5a4 4 0 0 1 0 5"/>',
  chart: '<path d="M4 20h16"/><path d="M7.5 20v-6M12 20V8.5M16.5 20v-8.5"/>',
}

const inner = ICONS[props.name] || ICONS.circle
</script>

<template>
  <svg
    class="ray-icon"
    :width="size"
    :height="size"
    viewBox="0 0 24 24"
    fill="none"
    stroke="currentColor"
    :stroke-width="strokeWidth"
    stroke-linecap="round"
    stroke-linejoin="round"
    :aria-hidden="label ? undefined : 'true'"
    :role="label ? 'img' : undefined"
    :aria-label="label || undefined"
    v-html="inner"
  />
</template>

<style scoped>
.ray-icon {
  display: block;
  flex: none;
  /* 与相邻文字视觉居中：em 盒子底部有空隙，图标下移 1px 更贴合 */
  transform: translateY(0.5px);
}
</style>
