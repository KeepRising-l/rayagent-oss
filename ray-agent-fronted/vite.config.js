import { fileURLToPath, URL } from 'node:url'
import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

const BACKEND = 'http://127.0.0.1:9090'

/**
 * 代理配置：/api 与 /bg 都转发到后端
 *
 * /bg 是动态背景视频，体积大，直接复用后端 static/bg 下的素材，不再复制一份进前端仓库。
 * SSE 流式回答必须显式关掉代理缓冲，否则增量会被攒成一坨再吐出来。
 */
const proxy = {
  '/api': {
    target: BACKEND,
    changeOrigin: true,
    configure(server) {
      server.on('proxyRes', (proxyRes) => {
        if (String(proxyRes.headers['content-type'] || '').includes('text/event-stream')) {
          proxyRes.headers['cache-control'] = 'no-cache, no-transform'
        }
      })
    },
  },
  '/bg': {
    target: BACKEND,
    changeOrigin: true,
  },
}

/**
 * ray-agent 前端（Vue 3 + Vite）
 *
 * dev（5173）：带 HMR，日常开发用
 * preview（4173）：跑 dist/ 真实产物，用来做端到端验收与截图（没有 HMR，不会被整页刷新打断）
 * 构建产物最终拷入后端 static/ 实现单包上线，history 路由由 SpaForwardController 兜底
 */
export default defineConfig({
  plugins: [vue()],
  resolve: {
    alias: {
      '@': fileURLToPath(new URL('./src', import.meta.url)),
    },
  },
  server: {
    port: 5173,
    strictPort: true,
    watch: {
      // Windows 上编辑器/工具链的原子写会留下 *.tmpdir / *.tmp，
      // chokidar 监听它们会抛 EBUSY 直接把 dev server 打挂，这里统一忽略
      ignored: ['**/.*.tmpdir/**', '**/*.tmp', '**/.git/**'],
    },
    proxy,
  },
  preview: {
    port: 4173,
    strictPort: true,
    proxy,
  },
  build: {
    outDir: 'dist',
    emptyOutDir: true,
    chunkSizeWarningLimit: 900,
  },
})
