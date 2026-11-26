import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const __dirname = path.dirname(fileURLToPath(import.meta.url))
const distDir = path.resolve(__dirname, '../dist')
const staticDir = path.resolve(__dirname, '../../ray-agent-runtime/src/main/resources/static')

if (!fs.existsSync(distDir)) {
  console.error(`[sync-static] 构建产物目录不存在: ${distDir}`)
  process.exit(1)
}

fs.mkdirSync(staticDir, { recursive: true })

// 清理旧的前端构建产物（保留 bg 等后端静态目录）
const preserveEntries = new Set(['bg'])
for (const entry of fs.readdirSync(staticDir)) {
  if (preserveEntries.has(entry)) continue
  fs.rmSync(path.join(staticDir, entry), { recursive: true, force: true })
}

// 递归复制 dist 到 static
fs.cpSync(distDir, staticDir, { recursive: true, force: true })
console.log(`[sync-static] 已同步前端构建产物: ${distDir} -> ${staticDir}`)
