import { Buffer } from 'buffer'

// The public index API stages one file at a time and cannot create unresolved
// entries. Use Git's ordinary v2 index for a merged tree, with stages 1/2/3.
// Zero stat fields deliberately force clients to recheck the working file.
const digest = async bytes => Buffer.from(await crypto.subtle.digest('SHA-1', bytes))

export async function encodeIndex(files, conflicts = new Map()) {
  const paths = [...new Set([...files.keys(), ...conflicts.keys()])].map(path => ({ path, raw: Buffer.from(path) }))
    .sort((a, b) => Buffer.compare(a.raw, b.raw))
  const header = Buffer.alloc(12)
  header.write('DIRC')
  header.writeUInt32BE(2, 4)
  const entries = []
  let size = 32
  for (const { path, raw } of paths) {
    const rows = conflicts.has(path) ? [null, ...conflicts.get(path)] : [files.get(path)]
    for (const [stage, value] of rows.entries()) {
      if (!value) continue
      const length = Math.ceil((63 + raw.length) / 8) * 8
      size += length
      if (size > 4194304 || !raw.length || raw.includes(0) || !/^[0-9a-f]{40}$/.test(value.oid)) {
        throw Error('Invalid or oversized index entry: ' + path)
      }
      const data = Buffer.alloc(length)
      data.writeUInt32BE(value.mode, 24)
      data.write(value.oid, 40, 20, 'hex')
      data.writeUInt16BE((stage << 12) | Math.min(raw.length, 4095), 60)
      raw.copy(data, 62)
      entries.push(data)
    }
  }
  header.writeUInt32BE(entries.length, 8)
  const data = Buffer.concat([header, ...entries])
  return Buffer.concat([data, await digest(data)])
}

export async function readIndex(repo) {
  const data = await repo.fs.promises.readFile(repo.dir + '/.git/index').catch(e => {
    if (e.code !== 'ENOENT') throw e
  })
  const files = new Map(), conflicts = new Map()
  if (!data) return { files, conflicts }
  const end = data.length - 20
  if (end < 12 || data.toString('ascii', 0, 4) !== 'DIRC' || ![2, 3].includes(data.readUInt32BE(4)) ||
      !(await digest(data.subarray(0, end))).equals(data.subarray(end))) throw Error('Invalid or unsupported Git index')
  const count = data.readUInt32BE(8)
  let pos = 12
  for (let i = 0; i < count; i++) {
    if (end - pos < 64) throw Error('Truncated Git index')
    const flags = data.readUInt16BE(pos + 60)
    const stage = (flags >> 12) & 3
    const start = pos + (flags & 0x4000 ? 64 : 62)
    const last = data.indexOf(0, start)
    if (last < start + 1 || last >= end) throw Error('Invalid Git index path')
    const path = new TextDecoder('utf-8', { fatal: true, ignoreBOM: true }).decode(data.subarray(start, last))
    const value = { oid: data.toString('hex', pos + 40, pos + 60), mode: data.readUInt32BE(pos + 24) }
    if (stage) {
      if (!conflicts.has(path)) conflicts.set(path, [])
      conflicts.get(path)[stage - 1] = value
    } else files.set(path, value)
    pos += Math.ceil((last + 1 - pos) / 8) * 8
  }
  return { files, conflicts }
}

export function conflictStatus([base, ours, theirs]) {
  if (!base) return ours && theirs ? 'AA' : ours ? 'AU' : 'UA'
  return ours && theirs ? 'UU' : ours ? 'UD' : theirs ? 'DU' : 'DD'
}

export async function listUnmerged(repo) {
  const { conflicts } = await readIndex(repo)
  const lines = []
  for (const [path, entries] of conflicts) {
    entries.forEach(({ oid, mode }, i) => lines.push(mode.toString(8) + ' ' + oid + ' ' + (i + 1) + '\t' + path))
  }
  return lines
}
