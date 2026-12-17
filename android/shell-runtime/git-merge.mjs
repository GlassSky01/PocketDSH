import { Buffer } from 'buffer'
import diff3 from 'diff3'
import { readBlob, readCommit, readTree, writeBlob, writeTree } from 'isomorphic-git'
import { safeFile } from './git-worktree.mjs'

export const same = (a, b) => a?.oid === b?.oid && a?.mode === b?.mode

export async function commitFiles(repo, id) {
  const files = new Map()
  if (!id) return files
  const { commit } = await readCommit({ ...repo, oid: id })
  async function visit(oid, prefix) {
    if (prefix.length > 4096) throw Error('Tree path too long')
    const { tree } = await readTree({ ...repo, oid })
    for (const item of tree) {
      if (item.path.includes('/')) throw Error('Invalid Git tree path')
      const path = safeFile(prefix + item.path)
      if (item.type === 'tree') await visit(item.oid, path + '/')
      else {
        if (item.type !== 'blob' || item.mode !== '100644') throw Error('Unsupported Git entry: ' + path)
        if (files.size >= 32768 || files.has(path)) throw Error('Invalid or oversized tree')
        files.set(path, { oid: item.oid, mode: 0o100644 })
      }
    }
  }
  await visit(commit.tree, '')
  return files
}

export async function saveTree(repo, files) {
  const root = new Map()
  for (const [filepath, entry] of files) {
    const parts = safeFile(filepath).split('/')
    const leaf = parts.pop()
    let folder = root
    for (const name of parts) {
      if (!folder.has(name)) folder.set(name, new Map())
      folder = folder.get(name)
      if (!(folder instanceof Map)) throw Error('File/directory conflict: ' + filepath)
    }
    if (folder.has(leaf) || entry.mode !== 0o100644) throw Error('Invalid tree entry: ' + filepath)
    folder.set(leaf, entry)
  }
  async function save(folder) {
    const tree = []
    for (const [path, entry] of folder) {
      if (entry instanceof Map) tree.push({ path, type: 'tree', mode: '040000', oid: await save(entry) })
      else tree.push({ path, type: 'blob', mode: '100644', oid: entry.oid })
    }
    return writeTree({ ...repo, tree })
  }
  return save(root)
}

export async function bytes(repo, entry) {
  return entry ? Buffer.from((await readBlob({ ...repo, oid: entry.oid })).blob) : null
}

const decoder = new TextDecoder('utf-8', { fatal: true, ignoreBOM: true })
function split(data) {
  if (!data) return []
  if (data.length > 262144 || data.includes(0)) return null
  try {
    const rows = decoder.decode(data).match(/[^\n]*\n|[^\n]+$/g) ?? []
    return rows.length <= 4096 ? rows : null
  } catch {
    return null
  }
}

function section(lines) {
  const value = lines.join('')
  return value && !value.endsWith('\n') ? value + '\n' : value
}

// A binary or oversized conflict stays byte-for-byte intact, with all available
// sides in the real index. Never decode it using replacement characters.
async function combine(repo, stages, label) {
  const [base, ours, theirs] = stages
  const versions = await Promise.all(stages.map(entry => bytes(repo, entry)))
  const [before, left, right] = versions.map(split)
  const unresolved = { conflict: true, data: versions[1] ?? versions[2] }
  if (!ours || !theirs || !before || !left || !right) return unresolved
  let conflict = false
  const merged = []
  for (const item of diff3(left, before, right)) {
    if (item.ok) merged.push(item.ok.join(''))
    else {
      conflict = true
      merged.push('<<<<<<< HEAD\n', section(item.conflict.a), '=======\n', section(item.conflict.b), '>>>>>>> ' + label + '\n')
    }
  }
  if (!base && !conflict) return unresolved
  return { conflict, data: Buffer.from(merged.join('')) }
}

function renames(base, side) {
  const missing = new Map()
  for (const [path, entry] of base) {
    if (!side.has(path)) missing.set(entry.oid, missing.has(entry.oid) ? null : path)
  }
  const pairs = new Map()
  for (const [path, entry] of side) {
    const from = missing.get(entry.oid)
    if (!from || base.has(path)) continue
    pairs.set(from, pairs.has(from) ? null : path)
  }
  return pairs
}

// Only move the other side's edits when there is a unique exact rename.
// Ambiguous rename/delete or two different destinations need manual review.
function alignRenames(base, left, right) {
  const a = renames(base, left), b = renames(base, right)
  for (const from of new Set([...a.keys(), ...b.keys()])) {
    const dest = a.get(from) || b.get(from)
    if (!dest || a.get(from) === b.get(from)) continue
    const other = a.get(from) ? right : left
    if (!other.has(from) || other.has(dest)) throw Error('Ambiguous rename conflict at ' + from)
    other.set(dest, other.get(from))
    other.delete(from)
    base.set(dest, base.get(from))
    base.delete(from)
  }
}

export async function mergeFiles(repo, baseFiles, ours, theirs, label) {
  const base = new Map(baseFiles), left = new Map(ours), right = new Map(theirs)
  alignRenames(base, left, right)
  const files = new Map(), conflicts = new Map(), markers = new Map()
  for (const path of new Set([...left.keys(), ...right.keys(), ...base.keys()])) {
    const old = base.get(path), a = left.get(path), b = right.get(path)
    let next
    if (same(a, b) || same(old, b)) next = a
    else if (same(old, a)) next = b
    else {
      const stages = [old, a, b]
      const { conflict, data } = await combine(repo, stages, label)
      if (conflict) {
        conflicts.set(path, stages)
        markers.set(path, data)
        continue
      }
      next = { oid: await writeBlob({ ...repo, blob: data }), mode: 0o100644 }
    }
    if (next) files.set(path, next)
  }
  return { files, conflicts, markers }
}
