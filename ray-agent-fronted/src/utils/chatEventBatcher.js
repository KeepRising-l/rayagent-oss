/** One queue per response. Metadata keeps its order; every exit flushes received text. */
export function createChatEventBatcher(onEvent, {
  delay = 32,
  maxChars = 8192,
  schedule = setTimeout,
  cancel = clearTimeout,
} = {}) {
  let chunks = [], size = 0, timer = null, firstDelta = true, closed = false

  function flush() {
    if (timer !== null) cancel(timer)
    timer = null
    if (!chunks.length) return
    const content = chunks.join('')
    chunks = []; size = 0
    onEvent({ type: 'delta', content })
  }

  return {
    push(event) {
      if (closed) return
      if (event.type !== 'delta') {
        flush()
        onEvent(event)
        return
      }
      if (!event.content) return
      if (firstDelta) {
        firstDelta = false
        onEvent(event)
        return
      }
      chunks.push(event.content)
      size += event.content.length
      if (size >= maxChars) flush()
      else if (timer === null) timer = schedule(flush, delay)
    },
    flush,
    close() {
      if (closed) return
      closed = true
      flush()
    },
  }
}
