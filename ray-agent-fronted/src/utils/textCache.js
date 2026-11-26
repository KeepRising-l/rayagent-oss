/** Bound both entry count and retained text; one large answer must not dominate the cache. */
export function createTextCache({ maxEntries = 600, maxChars = 2000000 } = {}) {
  const entries = new Map()
  let chars = 0
  return {
    get(key) {
      const value = entries.get(key)
      if (value !== undefined) { entries.delete(key); entries.set(key, value) }
      return value
    },
    set(key, value) {
      if (entries.has(key)) { chars -= key.length + entries.get(key).length; entries.delete(key) }
      const cost = key.length + value.length
      if (cost > maxChars) return
      entries.set(key, value); chars += cost
      while (entries.size > maxEntries || chars > maxChars) {
        const oldest = entries.keys().next().value
        chars -= oldest.length + entries.get(oldest).length
        entries.delete(oldest)
      }
    },
  }
}
