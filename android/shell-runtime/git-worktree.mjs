import { Buffer } from 'buffer'
import { isIgnored, listFiles, readBlob, readCommit, STAGE, TREE, updateIndex, walk, WORKDIR } from 'isomorphic-git'
import { checkPath, revision } from './git-diff.mjs'
import { workingOid } from './git-status.mjs'

export function safeFile(path) {
  checkPath(path)
  if (/[*?\x00-\x1f\\]/.test(path) || path.split('/').some(p => p.toLowerCase() === '.git')) {
    throw Error('Unsupported repository path: ' + path)
  }
  return path
}

function scope(paths, cwd, dir) {
  const here = cwd.slice(dir.length + 1)
  return paths.map(path => path === '.' ? here : safeFile(path.replace(/\/$/, '')))
}

const below = (file, prefix) => !prefix || file === prefix || file.startsWith(prefix + '/')

export async function changeIndex(current, filepath, oid, mode = 0o100644) {
  safeFile(filepath)
  if (oid && mode !== 0o100644) throw Error('Unsupported file mode: ' + filepath)
  await updateIndex({ ...current, filepath, ...(oid ? { oid, mode, add: true } : { remove: true, force: true }) })
}

export function restoreOptions(args) {
  let staged = false, work = false, source
  let i = 0
  while (i < args.length && args[i].startsWith('-')) {
    const arg = args[i++]
    if (arg === '--') break
    if (arg === '--staged' || arg === '-S') staged = true
    else if (arg === '--worktree' || arg === '-W') work = true
    else if (arg === '-SW' || arg === '-WS') staged = work = true
    else if (arg === '-s' || arg === '--source' || arg.startsWith('--source=')) {
      if (source !== undefined) throw Error('Specify only one restore source')
      source = arg.startsWith('--source=') ? arg.slice(9) : args[i++]
      if (!source || source.startsWith('-')) throw Error('Expected a restore source')
    } else throw Error('Unsupported restore option: ' + arg)
  }
  const paths = args.slice(i)
  if (!paths.length || paths.length > 96) throw Error('Specify 1 to 96 paths to restore')
  return { staged, work: work || !staged, source: source ?? (staged ? 'HEAD' : null), paths }
}

// Compare both layers before producing a single journaled write plan. In
// particular, a staged deletion followed by a new file must not lose the file.
export async function restoreFiles(repo, current, request, pending, cwd, options) {
  const { source, staged, work, paths, hard } = options
  const { dir } = repo
  if (!hard) await request('gitRestore', dir + '/.git/index')
  const specs = scope(paths, cwd, dir)
  const seen = new Set()
  const oid = source && !hard ? (await readCommit({ ...repo, oid: await revision(repo, source) })).oid : source
  const trees = [STAGE()]
  if (oid) trees.push(TREE({ ref: oid }))
  if (work) trees.push(WORKDIR({ refresh: false }))
  const jobs = await walk({ ...repo, trees,
    map: async (path, entries) => {
      if (path === '.') return
      const stage = entries[0], target = oid ? entries[1] : stage
      if (!stage && !target) return null
      if (!specs.some(p => below(path, p) || below(p, path))) return null
      const types = await Promise.all(entries.map(e => e?.type()))
      if (!types.includes('blob')) {
        if (types.includes('commit') && !types.includes('tree')) return null
        return
      }
      const selected = specs.filter(p => below(path, p))
      if (!selected.length) return null
      for (const p of selected) seen.add(p)
      safeFile(path)
      if (types.some(t => t && t !== 'blob') || (await Promise.all(entries.map(e => e?.mode()))).some(m => m && m !== 0o100644)) {
        throw Error('Unsupported file type or mode at ' + path)
      }
      const before = await stage?.oid()
      const after = await target?.oid()
      const file = work && entries.at(-1)
      if (work && !stage && file) throw Error('Untracked file would be overwritten: ' + path)
      const write = work && after !== await workingOid(repo, path, file)
      if (!write && (!staged || before === after)) return
      return { path, after, write, index: staged && before !== after }
    },
  })
  for (const spec of specs) if (spec && !seen.has(spec)) throw Error('Unknown tracked path: ' + spec)
  if (jobs.length > 96) throw Error('Restore exceeds 96 changed files')
  for (const { path, after, write, index } of jobs) {
    if (write) {
      const file = dir + '/' + path
      await request('gitCheckout', file)
      pending.set(file, after ? Buffer.from((await readBlob({ ...repo, oid: after })).blob) : null)
    }
    if (index) await changeIndex(current, path, after)
  }
}

// Enumerate first. Never call recursive delete on a provider. Directory removals
// are individual empty-directory operations, after all of their approved children.
export async function planClean(repo, args, cwd, request, pending) {
  let dry = false, force = false, folders = false
  let i = 0
  while (i < args.length && args[i].startsWith('-')) {
    const arg = args[i++]
    if (arg === '--') break
    const flags = arg === '--dry-run' ? 'n' : arg === '--force' ? 'f' : arg.slice(1)
    if (!/^[nfd]+$/.test(flags)) throw Error('Expected git clean -n|-f [-d] [-- paths]')
    for (const flag of flags) {
      if (flag === 'f' && force) throw Error('Removing nested repositories is unsupported')
      if (flag === 'f') force = true
      if (flag === 'd') folders = true
      if (flag === 'n') dry = true
    }
  }
  if (!dry && (!force || !pending)) throw Error('Preview with git clean -n before using -f')
  const specs = scope(args.slice(i), cwd, repo.dir)
  const base = cwd.slice(repo.dir.length + 1)
  if (!specs.length) specs.push(base)
  const indexed = new Set(await listFiles(repo))
  const parents = new Set()
  for (const path of indexed) {
    let n = path.lastIndexOf('/')
    while (n > 0) {
      parents.add(path.slice(0, n))
      n = path.lastIndexOf('/', n - 1)
    }
  }
  const remove = []
  const lines = []
  const visit = async dir => {
    const full = repo.dir + (dir ? '/' + dir : '')
    const names = (await repo.fs.promises.readdir(full)).sort()
    if (dir && names.some(n => n.toLowerCase() === '.git')) return false
    let empty = true
    for (const name of names) {
      const path = dir ? dir + '/' + name : name
      if (name.toLowerCase() === '.git' || indexed.has(path) || !specs.some(s => below(path, s) || below(s, path))) {
        empty = false
        continue
      }
      safeFile(path)
      if (!parents.has(path) && await isIgnored({ ...repo, filepath: path })) {
        empty = false
        continue
      }
      const folder = (await repo.fs.promises.stat(repo.dir + '/' + path)).isDirectory()
      const mark = lines.length
      if (folder && ((!folders && i === args.length && !parents.has(path) && !below(base, path)) || !await visit(path))) {
        empty = false
        continue
      }
      if (!specs.some(s => below(path, s)) || path === base || parents.has(path)) {
        empty = false
        continue
      }
      remove.push({ path, folder })
      lines.splice(mark, lines.length - mark, path + (folder ? '/' : ''))
    }
    return empty
  }
  await visit('')
  if (!dry && remove.length) {
    if (remove.length > 96) throw Error('Clean exceeds 96 entries. Narrow the paths.')
    await request('gitClean', repo.dir + '/.git/index')
    for (const { path, folder } of remove) {
      const key = repo.dir + '/' + path
      if (!await request(folder ? 'gitCleanDir' : 'gitCheckout', key)) throw Error('Path changed: ' + path)
      pending.set(key, null)
    }
  }
  return lines.map(line => (dry ? 'Would remove ' : 'Removing ') + line + '\n').join('')
}
