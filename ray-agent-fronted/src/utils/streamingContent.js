import { validateEnvelope } from './contentBlocks.js'

const OPEN = /^```ray-content[ \t]*$/
const CLOSE = /^```[ \t]*$/
const MAX_SOURCE = 300000

/**
 * Owned by one mounted message, never a global conversation cache.
 * Read appended lines once; only a closed fence is decoded. Completed blocks keep identity.
 * An authoritative rewrite resets scanning and reuses unchanged fences from a bounded memo.
 */
export function createContentParser() {
  const memo = new Map()
  const stats = { decodedFences: 0, resets: 0 }
  let memoChars = 0
  let previous = '', lineStart = 0, searchedTo = 0, committedEnd = 0
  let committed = [], open = null, part = 0, segment = 0, found = false, finished = false
  let lastSource = null, lastStreaming = null, lastResult = null

  function reset() {
    previous = ''; lineStart = 0; searchedTo = 0; committedEnd = 0
    committed = []; open = null; part = 0; segment = 0; found = false; finished = false
    stats.resets++
  }

  function decode(raw) {
    const entry = memo.get(part)
    if (entry?.raw === raw) return entry.blocks
    let blocks = null
    stats.decodedFences++
    try {
      const envelope = validateEnvelope(JSON.parse(raw))
      if (envelope) blocks = envelope.blocks.map(b => ({ ...b, id: `part${part}-${b.id}` }))
    } catch { /* The original fenced text remains visible on failure. */ }
    if (entry) { memoChars -= entry.raw.length; memo.delete(part) }
    memo.set(part, { raw, blocks }); memoChars += raw.length
    while (memoChars > MAX_SOURCE || memo.size > 80) {
      const key = memo.keys().next().value
      memoChars -= memo.get(key).raw.length
      memo.delete(key)
    }
    return blocks
  }

  function consumeLine(source, end, afterLine) {
    const rawLine = source.slice(lineStart, end)
    const line = afterLine > end ? rawLine.replace(/\r$/, '') : rawLine
    if (!open) {
      if (OPEN.test(line) && afterLine > end) open = { start: lineStart, body: afterLine }
      return
    }
    if (!CLOSE.test(line)) return
    if (open.start > committedEnd) committed.push({ id: `text-${segment++}`, type: 'markdown', text: source.slice(committedEnd, open.start) })
    const blocks = decode(source.slice(open.body, lineStart))
    if (blocks) { committed.push(...blocks); found = true }
    else committed.push({ id: `text-${segment++}`, type: 'markdown', text: source.slice(open.start, afterLine) })
    committedEnd = afterLine
    open = null
    part++
  }

  return {
    stats,
    parse(content, { streaming = false } = {}) {
      const source = String(content || '')
      if (source === lastSource && streaming === lastStreaming) return lastResult
      if (source.length > MAX_SOURCE) {
        this.clear()
        return null
      }
      if (finished || !source.startsWith(previous)) reset()
      // searchedTo includes a partial line: do not rescan a growing single-line JSON body.
      let end = source.indexOf('\n', searchedTo)
      while (end !== -1) {
        consumeLine(source, end, end + 1)
        lineStart = end + 1
        end = source.indexOf('\n', lineStart)
      }
      searchedTo = source.length
      if (!streaming && lineStart < source.length) consumeLine(source, source.length, source.length)

      const blocks = committed.slice()
      // At EOF during streaming, a closing line is tentative until its newline arrives.
      const pendingStart = open?.start ?? (streaming && OPEN.test(source.slice(lineStart)) ? lineStart : -1)
      if (streaming && pendingStart >= 0) {
        if (pendingStart > committedEnd) blocks.push({ id: `text-${segment}`, type: 'markdown', text: source.slice(committedEnd, pendingStart) })
        blocks.push({ id: 'pending-content', type: 'markdown', text: '正在生成内容组件…' })
      } else if (committedEnd < source.length) {
        blocks.push({ id: `text-${segment}`, type: 'markdown', text: source.slice(committedEnd) })
      }
      previous = source
      finished = !streaming
      lastSource = source; lastStreaming = streaming
      lastResult = (found || (streaming && pendingStart >= 0)) && blocks.length <= 80 ? { version: 1, blocks, pending: streaming } : null
      return lastResult
    },
    clear() {
      reset()
      memo.clear(); memoChars = 0
      lastSource = null; lastStreaming = null; lastResult = null
    },
  }
}
