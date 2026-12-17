import { Buffer } from 'buffer'
import { readBlob } from 'isomorphic-git'

export function renameFlag(arg) {
  if (arg === '--no-renames') return null
  if (arg === '--renames' || arg === '-M' || arg === '--find-renames') return 50
  const match = /^(?:-M|--find-renames=)(\d{1,3})(%?)$/.exec(arg)
  if (!match) return undefined
  const n = match[2] ? Number(match[1]) : 100 * Number('0.' + match[1])
  if (n > 100) throw Error('Expected rename similarity up to 100%')
  return n || 50
}

// Keep exact matches cheap, even on large trees. Similarity compares byte
// spans ending at a newline or the 64-byte boundary, without decoding UTF-8.
function spans(bytes) {
  const counts = new Map()
  const text = !bytes.subarray(0, 8000).includes(0)
  let from = 0
  for (let i = 0; i < bytes.length; i++) {
    if (bytes[i] !== 10 && i - from < 63 && i + 1 < bytes.length) continue
    let key = bytes.toString('latin1', from, i + 1)
    if (text && key.endsWith('\r\n')) key = key.slice(0, -2) + '\n'
    counts.set(key, (counts.get(key) ?? 0) + key.length)
    from = i + 1
  }
  return { counts, size: bytes.length }
}

function score(a, b) {
  const max = Math.max(a.size, b.size)
  if (!max) return 0
  let common = 0
  for (const [key, n] of a.counts) common += Math.min(n, b.counts.get(key) ?? 0)
  return Math.floor(100 * common / max)
}

export async function detectRenames(repo, removed, added, threshold) {
  const pairs = new Map()
  if (threshold == null || !added.length || !removed.length) return pairs
  const taken = new Set()
  const name = path => path.slice(path.lastIndexOf('/') + 1)
  const identical = new Map()
  for (const item of removed) {
    if (!identical.has(item.oid)) identical.set(item.oid, [])
    identical.get(item.oid).push(item)
  }
  for (const item of added) {
    const list = identical.get(item.oid)
    if (list?.length) {
      const i = Math.max(0, list.findIndex(old => name(old.path) === name(item.path)))
      const [old] = list.splice(i, 1)
      taken.add(old.path)
      pairs.set(item.path, { old, score: 100 })
    }
  }
  const sources = removed.filter(item => !taken.has(item.path))
  const targets = added.filter(item => !pairs.has(item.path))
  if (threshold >= 100 || !sources.length || !targets.length || sources.length * targets.length > 512) return pairs
  const memory = new Map()
  let total = 0
  async function load(item) {
    if (!memory.has(item.oid)) {
      if (total >= 2097152) return null
      const blob = item.read ? await item.read() : (await readBlob({ ...repo, oid: item.oid })).blob
      total += blob.length
      memory.set(item.oid, total > 2097152 || blob.length > 524288 ? null : spans(Buffer.from(blob)))
    }
    return memory.get(item.oid)
  }
  const candidates = []
  for (const old of sources) {
    const a = await load(old)
    if (!a?.size) continue
    for (const next of targets) {
      const b = await load(next)
      if (!b?.size || Math.min(a.size, b.size) * 100 < threshold * Math.max(a.size, b.size)) continue
      const value = score(a, b)
      if (value >= threshold) candidates.push({ old, next, score: value, sameName: name(old.path) === name(next.path) })
    }
  }
  candidates.sort((a, b) => b.score - a.score || Number(b.sameName) - Number(a.sameName))
  for (const { old, next, score } of candidates) {
    if (taken.has(old.path) || pairs.has(next.path)) continue
    taken.add(old.path)
    pairs.set(next.path, { old, score })
  }
  return pairs
}
