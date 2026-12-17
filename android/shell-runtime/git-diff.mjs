import { detectRenames, renameFlag } from './git-renames.mjs'
import { readIndex } from './git-index.mjs'
import { workingOid } from './git-status.mjs'
import { createTwoFilesPatch } from 'diff'
import { expandOid, readBlob, readCommit, resolveRef, STAGE, TREE, walk, WORKDIR } from 'isomorphic-git'

const decoder = new TextDecoder('utf-8', { fatal: true, ignoreBOM: true })
const empty = '0000000'
const working = () => WORKDIR({ refresh: false })

function text(bytes) {
  if (!bytes) return ''
  if (bytes.length > 1048576) throw Error('Blob exceeds 1 MiB')
  if (bytes.includes(0)) return null
  try { return decoder.decode(bytes) } catch { return null }
}

export function checkPath(path) {
  if (!path || path.split('/').some(part => !part || part === '.' || part === '..' || part === '.git') ||
    /[\\\x00-\x1f]/.test(path)) throw Error('Expected a repository-relative path')
  return path
}

export function logRef(name) {
  if (name === 'HEAD') return name
  const branch = name.replace(/^refs\/heads\//, '')
  if (!/^[\p{L}\p{N}_][\p{L}\p{N}_./-]{0,127}$/u.test(branch) || branch.includes('..') ||
      branch.split('/').some(p => !p || p.startsWith('.') || p.endsWith('.') || p.endsWith('.lock'))) {
    throw Error('Expected HEAD or a local branch')
  }
  return 'refs/heads/' + branch
}

export async function reflog(repo, name) {
  const path = repo.dir + '/.git/logs/' + logRef(name)
  const bytes = await repo.fs.promises.readFile(path).catch(e => {
    if (e.code === 'ENOENT') return null
    throw e
  })
  if (!bytes?.length) return []
  const text = decoder.decode(bytes)
  if (!text.endsWith('\n')) throw Error('Incomplete reflog')
  return text.slice(0, -1).split('\n').reverse().map(line => {
    const match = /^([0-9a-f]{40}) ([0-9a-f]{40}) [^\t]+(?:\t(.*))?$/.exec(line)
    if (!match) throw Error('Invalid reflog')
    return { old: match[1], oid: match[2], message: match[3] ?? '' }
  })
}

async function baseRevision(repo, name, entry) {
  if (entry !== undefined) {
    const rows = await reflog(repo, name)
    const n = Number(entry)
    const oid = n === rows.length ? rows.at(-1)?.old : rows[n]?.oid
    if (!oid || /^0+$/.test(oid)) {
      throw Error('No such reflog entry: ' + name + '@{' + entry + '}')
    }
    return oid
  }
  // A branch can look like an abbreviated object ID. Prefer the actual ref.
  try {
    return await resolveRef({ ...repo, ref: name })
  } catch (error) {
    if (error.code !== 'NotFoundError' || !/^[0-9a-f]{7,39}$/.test(name)) {
      throw error
    }
    return expandOid({ ...repo, oid: name })
  }
}

export async function revision(repo, ref) {
  const peel = ref.endsWith('^{commit}')
  if (peel) {
    ref = ref.slice(0, -9)
  }
  const parts = /^([\p{L}\p{N}_][\p{L}\p{N}_./-]*)(?:@\{(\d+)\})?(?:~(\d{1,2})|\^(\d{0,2}))?$/u.exec(ref)
  if (!parts || parts[1].includes('..')) {
    throw Error('Unsupported revision: ' + ref)
  }
  const [, name, entry, distance, parent] = parts
  let oid = await baseRevision(repo, checkPath(name), entry)
  if (peel || parent === '0' || distance === '0') {
    oid = (await readCommit({ ...repo, oid })).oid
  }
  // ~N follows the first parent N times. ^N selects the Nth parent once.
  const nth = parent === '' ? 1 : Number(parent ?? 0)
  const steps = nth ? 1 : Number(distance ?? 0)
  const index = nth ? nth - 1 : 0
  for (let n = 0; n < steps; n++) {
    oid = (await readCommit({ ...repo, oid })).commit.parent[index]
    if (!oid) {
      throw Error('No such ancestor: ' + ref)
    }
  }
  return oid
}

async function patch(repo, row, format, work, rename) {
  const { path, next, b } = row
  const { old, a, path: source } = rename?.old ?? row
  const from = old && (await old.mode()).toString(8)
  const to = next && (work && from ? from : (await next.mode()).toString(8))
  if (!rename && a === b && from === to) return
  if (format === '--name-only') return path + '\n'
  if (format === '--name-status' && rename) return 'R' + String(rename.score).padStart(3, '0') + '\t' + source + '\t' + path + '\n'
  if (format === '--name-status') return (!old ? 'A' : !next ? 'D' : 'M') + '\t' + path + '\n'

  let out = 'diff --git a/' + source + ' b/' + path + '\n'
  if (rename) out += 'similarity index ' + rename.score + '%\nrename from ' + source + '\nrename to ' + path + '\n'
  if (!old) out += 'new file mode ' + to + '\n'
  else if (!next) out += 'deleted file mode ' + from + '\n'
  else if (from !== to) out += 'old mode ' + from + '\nnew mode ' + to + '\n'
  if (a === b) return out
  out += 'index ' + (a?.slice(0, 7) ?? empty) + '..' + (b?.slice(0, 7) ?? empty) +
    (from === to ? ' ' + from : '') + '\n'
  const left = old ? 'a/' + source : '/dev/null'
  const right = next ? 'b/' + path : '/dev/null'
  const before = a ? text((await readBlob({ ...repo, oid: a })).blob) : ''
  const after = b ? text(work ? await next.content() : (await readBlob({ ...repo, oid: b })).blob) : ''
  if (before === null || after === null) return out + 'Binary files ' + left + ' and ' + right + ' differ\n'
  if (before === after) return out
  const unified = createTwoFilesPatch(left, right, before, after, undefined, undefined, { context: 3, timeout: 1500 })
  if (!unified) throw Error('Diff too complex. Narrow the path.')
  const lines = before.split('\n')
  return out + unified.slice(unified.indexOf('\n') + 1)
    .replace(/^@@ -(\d+)(?:,\d+)? \+[\d,]+ @@/gm, (line, start) => {
      const header = line.replace(/,1 /g, ' ')
      for (let i = Number(start) - 2; i >= 0; i--) {
        if (/^[a-zA-Z_$]/.test(lines[i])) return header + ' ' + lines[i].trimEnd().slice(0, 80)
      }
      return header
    })
}

async function compare(repo, left, right, work, paths, format, threshold) {
  const trees = left ? [left, right] : [right]
  if (work && left) trees.push(STAGE())
  let size = 0
  const rows = await walk({ ...repo, trees, map: async (path, entries) => {
    if (path === '.') return
    if (paths.length && !paths.some(p => p === path || path.startsWith(p + '/') || p.startsWith(path + '/'))) return null
    if (!left) entries.unshift(null)
    const [old, candidate, stage] = entries
    if (work && !old && !stage) return null
    // An untracked replacement of a staged deletion is not part of a HEAD diff.
    const next = work && !stage ? null : candidate
    const types = await Promise.all([old?.type(), next?.type()])
    if (types.every(type => !type || type === 'tree')) return
    if (types.some(type => type && type !== 'blob')) throw Error('Unsupported Git entry: ' + path)
    const [a, b] = await Promise.all([old?.oid(), work ? workingOid(repo, path, next) : next?.oid()])
    if (a === b && (work || await old?.mode() === await next?.mode())) return
    return { path, old, next, a, b }
  } })
  const removed = [], added = []
  for (const row of rows) {
    if (row.a && !row.b) removed.push({ ...row, oid: row.a })
    if (row.b && !row.a) added.push({ ...row, oid: row.b, read: work ? () => row.next.content() : undefined })
  }
  const pairs = await detectRenames(repo, removed, added, threshold)
  const skip = new Set([...pairs.values()].map(pair => pair.old.path))
  const out = []
  for (const row of rows) {
    if (skip.has(row.path)) continue
    const result = await patch(repo, row, format, work, pairs.get(row.path))
    size += result?.length ?? 0
    if (size > 60000) throw Error('Diff too large. Use --name-only or -- path.')
    out.push(result)
  }
  return out.join('')
}

export async function stagedBlob(repo, filepath) {
  const [oid] = await walk({ ...repo, trees: [STAGE()], map: async (path, [entry]) => {
    if (path === '.' || filepath.startsWith(path + '/')) return
    if (path !== filepath || await entry.type() !== 'blob') return null
    return entry.oid()
  } })
  if (!oid) throw Error('Not in the index: ' + filepath)
  return readBlob({ ...repo, oid })
}

export async function inspectGit(repo, cmd, args) {
  const sep = args.indexOf('--')
  const paths = sep < 0 ? [] : args.slice(sep + 1).map(checkPath)
  const flags = sep < 0 ? args : args.slice(0, sep)
  const refs = flags.filter(arg => !arg.startsWith('-'))
  const format = flags.find(arg => ['--name-only', '--name-status'].includes(arg))
  const staged = flags.includes('--cached') || flags.includes('--staged')
  let threshold = 50
  for (const flag of flags) {
    const value = renameFlag(flag)
    if (value !== undefined) threshold = value
  }
  const allowed = cmd === 'show' ? ['--oneline', '-s', '--no-patch'] : ['--staged', '--cached']
  if (flags.some(arg => arg.startsWith('-') && arg !== format && !allowed.includes(arg) && renameFlag(arg) === undefined)) throw Error('Unsupported git ' + cmd + ' option')
  if (cmd === 'show') {
    if (refs.length > 1) throw Error('Expected git show [revision[:path]]')
    const ref = refs[0] ?? 'HEAD'
    const colon = ref.indexOf(':')
    if (colon >= 0) {
      const side = /^:([123]):(.+)$/.exec(ref)
      if (side) {
        const entry = (await readIndex(repo)).conflicts.get(checkPath(side[2]))?.[Number(side[1]) - 1]
        if (!entry) throw Error('No such conflict side')
        const value = text((await readBlob({ ...repo, oid: entry.oid })).blob)
        if (value === null) throw Error('Cannot display binary file')
        return value
      }
      const filepath = checkPath(ref.slice(colon + 1))
      const { blob } = colon === 0 ? await stagedBlob(repo, filepath)
        : await readBlob({ ...repo, oid: await revision(repo, ref.slice(0, colon)), filepath })
      const value = text(blob)
      if (value === null) throw Error('Cannot display binary file')
      return value
    }
    const oid = await revision(repo, ref)
    const { commit } = await readCommit({ ...repo, oid })
    const author = commit.author
    const header = flags.includes('--oneline') ? oid.slice(0, 7) + ' ' + commit.message.split('\n')[0] + '\n'
      : 'commit ' + oid + '\nAuthor: ' + author.name + ' <' + author.email + '>\nDate:   ' +
        new Date(author.timestamp * 1000).toISOString() + '\n\n' + commit.message.trimEnd().replace(/^/gm, '    ') + '\n'
    if (flags.includes('-s') || flags.includes('--no-patch')) return header
    const parent = commit.parent[0]
    const changes = await compare(repo, parent && TREE({ ref: parent }), TREE({ ref: oid }), false, paths, format, threshold)
    return header + (changes && !flags.includes('--oneline') ? '\n' : '') + changes
  }
  if (refs.length > (staged ? 1 : 2)) throw Error('Expected git diff [--cached] [revision] [-- path]')
  const tree = async ref => TREE({ ref: await revision(repo, ref) })
  const left = refs.length ? await tree(refs[0]) : staged ? TREE({ ref: 'HEAD' }) : STAGE()
  const work = !staged && refs.length < 2
  const right = work ? working() : staged ? STAGE() : await tree(refs[1])
  return compare(repo, left, right, work, paths, format, threshold)
}
