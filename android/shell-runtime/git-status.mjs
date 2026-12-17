import { detectRenames, renameFlag } from './git-renames.mjs'
import { readIndex, conflictStatus } from './git-index.mjs'
import { getConfig, isIgnored, STAGE, TREE, walk, WORKDIR } from 'isomorphic-git'

// The Android provider has no reliable stat cache. Read bytes only when a patch
// needs them. Preserve isomorphic-git's conversion rules for autocrlf repositories.
export async function workingOid(repo, path, entry) {
  if (!entry) {
    return undefined
  }
  if (repo.hash) {
    repo.raw ??= getConfig({ ...repo, path: 'core.autocrlf' })
      .then(value => !value || String(value).toLowerCase() === 'false')
    if (await repo.raw) {
      return repo.hash(repo.dir + '/' + path)
    }
  }
  return entry.oid()
}

export async function statusRows(repo, paths = [], untracked = true) {
  return walk({ ...repo, trees: [TREE({ ref: 'HEAD' }), WORKDIR({ refresh: false }), STAGE()],
    map: async (path, [head, work, stage]) => {
      if (path === '.') {
        return
      }
      if (paths.length && !paths.some(p => path === p || path.startsWith(p + '/') || p.startsWith(path + '/'))) {
        return null
      }
      if (!head && !stage && (!untracked || await isIgnored({ ...repo, filepath: path }))) {
        return null
      }
      const types = await Promise.all([head?.type(), work?.type(), stage?.type()])
      if (types.includes('commit')) {
        return null
      }
      if (!types.includes('blob')) {
        return
      }
      const a = types[0] === 'blob' ? await head.oid() : undefined
      const b = types[2] === 'blob' ? await stage.oid() : undefined
      let w
      if (types[1] === 'blob') {
        w = a || b ? await workingOid(repo, path, work) : 'untracked'
      }
      const versions = [undefined, a, w, b]
      return { path, a, b, values: [path, versions.indexOf(a), versions.indexOf(w), versions.indexOf(b)] }
    },
  })
}

export async function matrix(repo, paths) {
  return (await statusRows(repo, paths)).map(row => row.values)
}

// A staged delete followed by an untracked replacement is two status rows.
// Pair exact renames once, even when several paths share the same content.
export async function status(repo, args, checkPath) {
  const split = args.indexOf('--')
  const flags = split === -1 ? args : args.slice(0, split)
  const paths = split === -1 ? [] : args.slice(split + 1).map(checkPath)
  const supported = new Set(['--short', '-s', '--porcelain', '--porcelain=v1', '-uno', '-uall',
    '--untracked-files=no', '--untracked-files=all', '--no-renames', '--renames'])
  if (flags.some(flag => !supported.has(flag) && renameFlag(flag) === undefined)) {
    throw Error('Expected git status --short [-- path]')
  }
  const include = !flags.some(flag => flag === '-uno' || flag === '--untracked-files=no')
  const { conflicts } = await readIndex(repo)
  const rows = await statusRows(repo, paths, include)
  let threshold = 50
  for (const flag of flags) {
    const value = renameFlag(flag)
    if (value !== undefined) threshold = value
  }
  const removed = [], added = []
  for (const { path, a, b } of rows) {
    if (conflicts.has(path)) continue
    if (a && !b) removed.push({ path, oid: a })
    if (b && !a) added.push({ path, oid: b })
  }
  const pairs = await detectRenames(repo, removed, added, threshold)
  const code = (a, b) => a === b ? ' ' : !a ? 'A' : !b ? 'D' : 'M'
  const renamed = new Set()
  const tracked = []
  const other = []
  for (const { values: [path, head, work, index] } of rows) {
    if (conflicts.has(path)) continue
    if (!index && work && include) {
      other.push('?? ' + path)
    }
    const source = pairs.get(path)?.old.path
    if (source) {
      renamed.add(source)
    }
    const xy = (source ? 'R' : code(head, index)) + (index ? code(index, work) : ' ')
    if (xy !== '  ') {
      tracked.push({ path, text: xy + ' ' + (source ? source + ' -> ' : '') + path })
    }
  }
  for (const [path, sides] of conflicts) {
    if (paths.length && !paths.some(p => path === p || path.startsWith(p + '/'))) continue
    tracked.push({ path, text: conflictStatus(sides) + ' ' + path })
  }
  if (conflicts.size) tracked.sort((a, b) => a.path < b.path ? -1 : a.path > b.path ? 1 : 0)
  return [...tracked.filter(row => !renamed.has(row.path)).map(row => row.text), ...other]
}
