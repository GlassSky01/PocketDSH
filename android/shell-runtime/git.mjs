import { checkPath, inspectGit, logRef, reflog, revision } from './git-diff.mjs'
import { listUnmerged, readIndex } from './git-index.mjs'
import { planSequence, sequenceState, sequencing, takeSide } from './git-sequence.mjs'
import { planClean, restoreFiles, restoreOptions, safeFile } from './git-worktree.mjs'
import { history } from './git-history.mjs'
import { planTag, tagQuery, tags } from './git-tags.mjs'
import { matrix, status } from './git-status.mjs'
import { commitOptions, planCommit } from './git-commit.mjs'
import { Buffer } from 'buffer'
import { isDescendent, writeBlob, writeTree, readCommit, readBlob, STAGE, TREE, walk, add, commit, getConfig, init, setConfig, remove, resetIndex, currentBranch, listBranches, listFiles, resolveRef } from 'isomorphic-git'

const missing = () => { throw Object.assign(Error('Missing path'), { code: 'ENOENT' }) }
const denied = async () => { throw Object.assign(Error('Git is read-only'), { code: 'EROFS' }) }
const parent = path => path.slice(0, path.lastIndexOf('/'))

// Resolve metadata through the same grant as cwd. Never follow .git files into another tree.
async function repository(cwd, request) {
  const root = ['/work', '/home/user/.dsh'].find(base => cwd === base || cwd.startsWith(base + '/'))
  if (!root) throw Error('Outside granted directories')
  const listings = new Map()
  const files = new Map()
  function list(path) {
    if (!listings.has(path)) listings.set(path, request('list', path))
    return listings.get(path)
  }
  let dir = cwd
  while (true) {
    const names = await list(dir)
    if (names.includes('.git/')) break
    if (names.includes('.git')) throw Error('Linked .git files are unsupported')
    if (dir === root) throw Error('No .git directory in this grant')
    dir = parent(dir)
  }

  async function type(path) {
    if (path === dir + '/.') return 'dir'
    if (path === dir) return 'dir'
    if (!path?.startsWith(dir + '/') || path.split('/').some(p => p === '..' || p === '.')) missing()
    const base = parent(path)
    if (await type(base) !== 'dir') missing()
    const names = await list(base)
    const name = path.slice(base.length + 1)
    if (names.includes(name + '/')) return 'dir'
    if (names.includes(name)) return 'file'
    missing()
  }
  async function stat(path) {
    const folder = await type(path) === 'dir'
    // Providers have no portable inode or timestamp. Force content comparison.
    return { mode: folder ? 0o40755 : 0o100644, size: -1, ctimeMs: 0, mtimeMs: Date.now(),
      dev: 0, ino: 0, uid: 0, gid: 0, isDirectory: () => folder, isFile: () => !folder,
      isSymbolicLink: () => false }
  }
  const promises = {
    stat, lstat: stat, writeFile: denied, unlink: denied, mkdir: denied, rmdir: denied,
    readlink: denied, symlink: denied,
    async readdir(path) {
      if (path === dir + '/.') path = dir
      if (await type(path) !== 'dir') missing()
      return (await list(path)).map(name => name.replace(/\/$/, ''))
    },
    async readFile(path, options) {
      if (!files.has(path)) {
        const relative = path.slice(dir.length + 1)
        if (request.gitPacked && /^\.git\/objects\/pack\/[^/]+\.pack$/.test(relative)) {
          throw Error('A packed Git object was unavailable')
        }
        const file = (async () => {
          try {
            if (await type(path) !== 'file') {
              missing()
            }
          } catch (error) {
            if (request.gitPacked && error.code === 'ENOENT' && path.startsWith(dir + '/') &&
                /^\.git\/objects\/[0-9a-f]{2}\/[0-9a-f]{38}$/.test(relative)) {
              const value = await request.gitPacked(path)
              if (value) {
                return Buffer.from(value, 'base64')
              }
            }
            throw error
          }
          return Buffer.from(await request('gitRead', path), 'base64')
        })()
        files.set(path, file)
      }
      const data = await files.get(path)
      const encoding = typeof options === 'string' ? options : options?.encoding
      return encoding ? data.toString(encoding) : data
    },
  }
  return { dir, fs: { promises }, cache: {}, hash: request.gitHash }
}

async function run(repo, [cmd, ...args]) {
  const flags = args.join(' ')
  if (cmd === 'branch' && ['', '--show-current'].includes(flags)) {
    const branch = await currentBranch(repo)
    if (flags) return branch ? [branch] : []
    return (await listBranches(repo)).map(name => (branch === name ? '* ' : '  ') + name)
  }
  if (cmd === 'rev-parse') {
    if (flags === '--show-toplevel') return [repo.dir]
    if (flags === '--abbrev-ref HEAD') return [await currentBranch(repo) || 'HEAD']
    const ref = args.pop()
    if (!ref || ref.startsWith('-') || args.some(arg => arg !== '--short' && arg !== '--verify')) {
      throw Error('Expected git rev-parse [--short] [--verify] revision')
    }
    const oid = await revision(repo, ref)
    if (args.includes('--verify')) {
      await readCommit({ ...repo, oid })
    }
    return [args.includes('--short') ? oid.slice(0, 7) : oid]
  }
  if (cmd === 'ls-files' && ['-u', '--unmerged'].includes(flags)) return listUnmerged(repo)
  if (cmd === 'ls-files' && !flags) return listFiles(repo)
  if (cmd === 'status') {
    return status(repo, args, checkPath)
  }
  if (cmd === 'reflog') {
    if (args[0] === 'show') args.shift()
    let limit = 99
    let name
    while (args.length) {
      const arg = args.shift()
      if (arg === '--oneline') continue
      if (arg.startsWith('-')) {
        const count = arg === '-n' ? args.shift() : arg.replace(/^-n?/, '')
        if (!/^[1-9]\d?$/.test(count)) throw Error('Expected reflog show [-n 1..99] [HEAD|branch]')
        limit = Number(count)
      } else if (!name) name = arg
      else throw Error('Expected one local branch')
    }
    name ??= 'HEAD'
    const rows = await reflog(repo, name)
    if (!rows.length && name !== 'HEAD') await resolveRef({ ...repo, ref: logRef(name) })
    return rows.slice(0, limit).map(({ oid, message }, i) => oid.slice(0, 7) + ' ' +
      name.replace(/^refs\/heads\//, '') + '@{' + i + '}: ' + message)
  }
  if (cmd === 'log') {
    return history(repo, args)
  }
  if (cmd === 'tag' && tagQuery(args)) {
    return tags(repo, args)
  }
  throw Error('Supported local Git commands: init, config, status, branch, tag, switch, merge, rebase, cherry-pick, revert, stash, reset, clean, reflog, rev-parse, ls-files, log, diff, show, add, restore, commit')
}

async function initialize(dir, args, drive) {
  let defaultBranch = 'main'
  if (args.length) {
    if (args.length !== 2 || args[0] !== '-b') throw Error('Expected git init [-b branch]')
    defaultBranch = args[1]
    if (!/^[\w][\w./-]{0,127}$/.test(defaultBranch) || defaultBranch.includes('..') ||
        defaultBranch.split('/').some(p => !p || p.startsWith('.') || p.endsWith('.') || p.endsWith('.lock'))) {
      throw Error('Invalid initial branch')
    }
  }
  if (dir.split('/').some(part => part.toLowerCase() === '.git')) throw Error('Cannot initialize inside Git metadata')
  const meta = dir + '/.git'
  if ((await drive.fs.readdir(dir)).some(name => name.toLowerCase() === '.git')) {
    throw Error('A .git entry already exists. Existing repositories are never reinitialized.')
  }
  // Populate only the virtual drive. The normal script approval and conflict checks apply.
  const promises = {
    stat: async () => missing(), lstat: async () => missing(), readFile: async () => missing(),
    unlink: denied, rmdir: denied, readlink: denied, symlink: denied, readdir: denied,
    mkdir: path => drive.fs.mkdir(path, { recursive: true }),
    writeFile: (path, value) => drive.fs.writeFile(path, value),
  }
  await init({ fs: { promises }, dir, defaultBranch, noHooks: true })
  return 'Initialized empty Git repository in ' + meta + '/\n'
}

async function identity(repo, args, plan, request) {
  const options = args.slice()
  if (options[0] === '--local') options.shift()
  const get = options[0] === '--get'
  if (get) options.shift()
  const [path, value] = options
  if (!['user.name', 'user.email'].includes(path) || options.length > (get ? 1 : 2)) {
    throw Error('Expected git config [--local] user.name|user.email [value]')
  }
  if (value === undefined) {
    const current = await getConfig({ ...repo, path })
    if (current === undefined) return { exitCode: 1, stdout: '', stderr: '' }
    return { exitCode: 0, stdout: current + '\n', stderr: '' }
  }
  if (!plan || !value.trim() || value.trim() !== value || value.length > 254 || /[\\\x00-\x1f\x7f"<>;#]/.test(value) ||
      (path === 'user.email' && !/^[^\s@]+@[^\s@]+$/.test(value))) throw Error('Invalid local Git identity')
  const config = repo.dir + '/.git/config'
  await request('gitWatch', repo.dir + '/.git/HEAD')
  await request('gitWatch', config)
  const promises = { ...repo.fs.promises, writeFile: (file, data) => {
    if (file !== config) return denied()
    // Keep unrelated config lines out of the conversation's text diff.
    const bytes = Buffer.from(data)
    if (bytes.length > 1048576) throw Error('Git config exceeds 1 MiB')
    plan.entries = [{ path: file, bytes: bytes.toString('base64') }]
  } }
  await setConfig({ ...repo, fs: { promises }, path, value })
  return { exitCode: 0, stdout: '', stderr: '' }
}

async function changedFiles(repo, cwd) {
  const scope = cwd.slice(repo.dir.length + 1)
  const rows = await matrix(repo, scope ? [scope] : [])
  const paths = rows.filter(([path, , work, stage]) => work !== stage &&
    (!scope || path.startsWith(scope + '/'))).map(([path]) => path)
  await rejectNested(repo, paths)
  return paths
}

async function rejectNested(repo, paths) {
  // A nested repository must not be flattened into the parent index.
  const checked = new Set()
  for (const path of paths) {
    let dir = parent(repo.dir + '/' + path)
    while (dir !== repo.dir && !checked.has(dir)) {
      checked.add(dir)
      const entries = await repo.fs.promises.readdir(dir).catch(e => { if (e.code === 'ENOENT') return []; throw e })
      if (entries.some(name => name.toLowerCase() === '.git')) throw Error('Nested repository: ' + dir)
      dir = parent(dir)
    }
  }
}

async function switchFiles(repo, current, request, pending, head, target, { stash = false, savedIndex } = {}) {
  const { dir, fs: { promises: disk } } = repo
  // A stash may change the index even when the working copy matches HEAD.
  const trees = [TREE({ ref: head }), TREE({ ref: target }), STAGE()]
  if (savedIndex) trees.push(TREE({ ref: savedIndex }))
  const changes = await walk({ ...repo, trees,
    map: async (path, [before, after, index, saved]) => {
      if (path === '.') return
      const [a, b, staged] = await Promise.all([before?.oid(), after?.oid(), saved?.oid()])
      const mode = await before?.mode()
      const sameWork = a === b && mode === await after?.mode()
      const sameIndex = savedIndex && a === staged && mode === await saved?.mode()
      if (sameWork && (!savedIndex || sameIndex)) return null
      const entries = [before, after, saved].filter(Boolean)
      const types = await Promise.all(entries.map(entry => entry.type()))
      if (types.every(type => type === 'tree')) return
      if (types.some(type => type !== 'blob') ||
          (await Promise.all(entries.map(entry => entry.mode()))).some(mode => mode !== 0o100644)) {
        throw Error('Unsupported type or mode change: ' + path)
      }
      if (path.split('/').some(p => !p || ['.', '..', '.git'].includes(p.toLowerCase())) || /[\\\x00-\x1f]/.test(path)) {
        throw Error('Unsupported repository path')
      }
      if (a !== await index?.oid() || await before?.mode() !== await index?.mode()) {
        throw Error('Staged changes would be overwritten: ' + path)
      }
      return { path, a, b, sameIndex }
    },
  })
  if (changes.length > 30) throw Error('Switch exceeds 30 changed files')
  for (const { path, a, b, sameIndex } of changes) {
    const file = dir + '/' + path
    const exists = await request('gitCheckout', file)
    if (a ? !exists || !Buffer.from((await readBlob({ ...repo, oid: a })).blob).equals(await disk.readFile(file)) : exists) {
      throw Error('Local changes would be overwritten: ' + path)
    }
    if (a !== b) pending.set(file, b ? Buffer.from((await readBlob({ ...repo, oid: b })).blob) : null)
    if (stash && (savedIndex ? sameIndex : a)) continue
    await resetIndex({ fs: current.fs, cache: current.cache, gitdir: dir + '/.git', ref: savedIndex || target, filepath: path })
  }
}

async function stashStack(repo) {
  const meta = repo.dir + '/.git/'
  async function text(path) {
    try { return new TextDecoder('utf-8', { fatal: true }).decode(await repo.fs.promises.readFile(meta + path)) }
    catch (e) { if (e.code === 'ENOENT') return ''; throw e }
  }
  const ref = (await text('refs/stash')).trim()
  const log = await text('logs/refs/stash')
  const rows = log ? log.split('\n').slice(0, -1).map(line => {
    const match = /^[0-9a-f]{40} ([0-9a-f]{40}) [^\t]+\t(.*)$/.exec(line)
    if (!match) throw Error('Unsupported stash log')
    return { oid: match[1], message: match[2], line }
  }) : []
  if ((log && !log.endsWith('\n')) || (rows.at(-1)?.oid ?? '') !== ref ||
      / refs\/stash$/m.test(await text('packed-refs'))) throw Error('Inconsistent or packed stash reference')
  return { rows, log, ref }
}

// Git stores untracked files in a separate root commit, never in the index.
async function saveUntracked(current, request, paths, restore, snapshot) {
  const root = new Map()
  for (const filepath of paths) {
    const file = current.dir + '/' + filepath
    if (!await request('gitCheckout', file)) throw Error('File changed: ' + filepath)
    const parts = filepath.split('/')
    const name = parts.pop()
    let folder = root
    for (const part of parts) {
      if (!folder.has(part)) folder.set(part, new Map())
      folder = folder.get(part)
    }
    const blob = await current.fs.promises.readFile(file)
    folder.set(name, await writeBlob({ ...current, blob }))
    restore.set(file, null)
  }
  async function build(folder) {
    const tree = []
    for (const [path, value] of folder) {
      tree.push(value instanceof Map
        ? { path, type: 'tree', mode: '040000', oid: await build(value) }
        : { path, type: 'blob', mode: '100644', oid: value })
    }
    return writeTree({ ...current, tree })
  }
  const oid = await snapshot('untracked files', [], await build(root))
  for (const filepath of paths) {
    const saved = await readBlob({ ...current, oid, filepath })
    if (!Buffer.from(saved.blob).equals(await current.fs.promises.readFile(current.dir + '/' + filepath))) {
      throw Error('Could not save exact file contents: ' + filepath)
    }
  }
  return oid
}

async function restoreUntracked(repo, request, pending, ref) {
  const paths = await walk({ ...repo, trees: [TREE({ ref }), STAGE()], map: async (path, [entry, index]) => {
    if (!entry || path === '.' || await entry.type() === 'tree') return
    if (await entry.mode() !== 0o100644 || index || pending.has(repo.dir + '/' + path) ||
        path.split('/').some(p => !p || ['.', '..', '.git'].includes(p.toLowerCase())) || /[\\\x00-\x1f]/.test(path)) {
      throw Error('Unsupported or tracked stash path: ' + path)
    }
    return path
  } })
  await rejectNested(repo, paths)
  for (const filepath of paths) {
    const file = repo.dir + '/' + filepath
    if (await request('gitCheckout', file)) throw Error('Untracked file would be overwritten: ' + filepath)
    pending.set(file, Buffer.from((await readBlob({ ...repo, oid: ref, filepath })).blob))
  }
}

async function planStash(repo, current, request, pending, options, ref) {
  const args = options.slice()
  const action = !args.length || args[0].startsWith('-') ? 'push' : args.shift()
  const withIndex = ['pop', 'apply'].includes(action) && args.includes('--index')
  if (withIndex) args.splice(args.indexOf('--index'), 1)
  let include = false
  let label
  if (action === 'push') {
    while (args.length) {
      const flag = args.shift()
      if (!include && ['-u', '--include-untracked'].includes(flag)) include = true
      else if (flag === '-m' && !label && args[0]?.trim() && !/[\x00-\x1f]/.test(args[0])) label = args.shift()
      else throw Error('Expected stash push [-u] [-m message]')
    }
  } else if (!['apply', 'pop', 'drop'].includes(action) || args.length > 1 ||
      (args.length && !/^(?:stash@\{\d+\}|\d+)$/.test(args[0]))) {
    throw Error('Expected stash apply|pop [--index] [stash@{n}] or stash drop [stash@{n}]')
  }
  const meta = repo.dir + '/.git/'
  const pointer = meta + 'refs/stash'
  const history = meta + 'logs/refs/stash'
  await request('gitStash', pointer)
  await request('gitWatch', history)
  const stack = await stashStack(repo)
  if (action !== 'push') {
    const number = Number(args[0]?.match(/\d+/)?.[0] ?? 0)
    const pos = stack.rows.length - 1 - number
    const row = stack.rows[pos]
    if (!row) throw Error('No such stash entry')
    if (action !== 'drop') {
      const { commit: { parent } } = await readCommit({ ...repo, oid: row.oid })
      if (![2, 3].includes(parent.length)) throw Error('Unsupported stash commit')
      await switchFiles(repo, current, request, pending, parent[0], row.oid,
        { stash: true, savedIndex: withIndex ? parent[1] : undefined })
      if (parent[2]) await restoreUntracked(repo, request, pending, parent[2])
      if (!pending.size) throw Error('No working tree changes to restore')
    }
    if (action !== 'apply') {
      stack.rows.splice(pos, 1)
      // Repair the next reflog entry's predecessor after removing a middle entry.
      const next = stack.rows[pos]
      if (next) next.line = row.line.slice(0, 40) + next.line.slice(40)
      pending.set(history, stack.rows.length ? Buffer.from(stack.rows.map(r => r.line + '\n').join('')) : null)
      pending.set(pointer, stack.rows.length ? Buffer.from(stack.rows.at(-1).oid + '\n') : null)
    }
    return (action === 'drop' ? 'Dropped' : 'Applied') + ' stash@{' + number + '}\n'
  }

  const head = await resolveRef({ ...repo, ref })
  const rows = await matrix(repo)
  const changes = rows.filter(([, h, w, i]) => (h || i) && (h !== i || w !== i))
  const untracked = include ? rows.filter(([, h, w, i]) => !h && !i && w).map(([path]) => path) : []
  if (!changes.length && !untracked.length) return 'No local changes to save\n'
  if (changes.length + untracked.length > 30) throw Error('Stash exceeds 30 changed files')
  await rejectNested(repo, untracked)
  const changed = new Set(changes.map(([file]) => file))
  await walk({ ...repo, trees: [TREE({ ref: head }), STAGE()], map: async (path, entries) => {
    if (!changed.has(path)) return
    for (const entry of entries) if (entry && await entry.mode() !== 0o100644) throw Error('Unsupported file mode: ' + path)
  } })
  const name = await getConfig({ ...repo, path: 'user.name' })
  const email = await getConfig({ ...repo, path: 'user.email' })
  if (!name || !email || /[<>\x00-\x1f]/.test(name + email)) throw Error('Set a valid local Git identity first')
  const author = { name, email, timestamp: Math.floor(Date.now() / 1000), timezoneOffset: 0 }
  const branch = ref.slice(11)
  const message = label ? 'On ' + branch + ': ' + label : 'WIP on ' + branch + ': ' + head.slice(0, 7)
  const snapshot = (message, parent, tree) => commit({ ...current, tree, author, committer: author, message, parent, noUpdateBranch: true })
  const index = await snapshot('index on ' + branch, [head])
  const restore = new Map()
  for (const [filepath, h, w, i] of changes) {
    const path = repo.dir + '/' + filepath
    if (await request('gitCheckout', path) !== Boolean(w)) throw Error('File changed: ' + filepath)
    if (i !== w) {
      if (w) await add({ ...current, filepath })
      else await remove({ ...current, filepath })
    }
    if (h !== w) restore.set(path, h ? Buffer.from((await readBlob({ ...repo, oid: head, filepath })).blob) : null)
  }
  const parents = [head, index]
  if (include) parents.push(await saveUntracked(current, request, untracked, restore, snapshot))
  const oid = await snapshot(message, parents)
  // Check each captured blob before resetting any path, including ignored and binary files.
  for (const [filepath, h, w, i] of changes) {
    const path = repo.dir + '/' + filepath
    if (w && !Buffer.from((await readBlob({ ...current, oid, filepath })).blob).equals(await repo.fs.promises.readFile(path))) {
      throw Error('Could not save exact file contents: ' + filepath)
    }
    await resetIndex({ ...current, ref: head, filepath })
  }
  for (const [path, data] of pending) {
    if (!path.startsWith(meta + 'objects/')) continue
    const existing = await repo.fs.promises.readFile(path).catch(e => { if (e.code !== 'ENOENT') throw e })
    if (existing) {
      if (!data.equals(existing)) throw Error('Existing Git object differs')
      pending.delete(path)
    }
  }
  const line = (stack.ref || '0'.repeat(40)) + ' ' + oid + ' ' + name + ' <' + email + '> ' + author.timestamp + ' +0000\t' + message + '\n'
  pending.set(history, Buffer.from(stack.log + line))
  pending.set(pointer, Buffer.from(oid + '\n'))
  for (const [path, data] of restore) pending.set(path, data)
  return 'Saved working directory and index state ' + message + '\n'
}

async function planBranch(repo, current, request, pending, cmd, options, ref) {
  const meta = repo.dir + '/.git/'
  const merging = cmd === 'merge'
  const only = options[0] === '--ff-only'
  if (merging && only) options = options.slice(1)
  const deleting = cmd === 'branch' && options[0] === '-d'
  const creating = cmd === 'branch' ? !deleting : !merging && options[0] === (cmd === 'switch' ? '-c' : '-b')
  const name = options.at(-1)
  if (options.length !== (deleting || (creating && cmd !== 'branch') ? 2 : 1) ||
      !/^[\p{L}\p{N}_][\p{L}\p{N}_./-]{0,127}$/u.test(name) || name === 'HEAD' || name.includes('..') ||
      name.split('/').some(p => !p || p.startsWith('.') || p.endsWith('.') || p.endsWith('.lock'))) {
    throw Error('Expected a local branch name; force operations are unsupported')
  }
  const dest = 'refs/heads/' + name
  const branches = await listBranches(repo)
  const exists = branches.includes(name)
  if (creating && branches.some(b => {
    const a = b.toLowerCase(), n = name.toLowerCase()
    return a === n || a.startsWith(n + '/') || n.startsWith(a + '/')
  })) throw Error('Branch already exists or conflicts with another branch')
  if (!creating && !exists) throw Error('Unknown local branch: ' + name)
  if (dest === ref) {
    if (deleting) throw Error('Cannot delete the current branch')
    if (merging) return 'Already up to date.\n'
    return 'Already on ' + name + '\n'
  }
  const oid = await resolveRef({ ...repo, ref })
  const target = creating ? oid : await resolveRef({ ...repo, ref: dest })
  if (merging) {
    if (oid === target || await isDescendent({ ...repo, oid, ancestor: target })) return 'Already up to date.\n'
    if (!await isDescendent({ ...repo, oid: target, ancestor: oid })) {
      if (only) throw Error('Branches have diverged. Fast-forward is not possible.')
      return null
    }
    await request('gitMerge', meta + dest)
    await switchFiles(repo, current, request, pending, oid, target)
    pending.set(meta + ref, Buffer.from(target + '\n'))
    return 'Updating ' + oid.slice(0, 7) + '..' + target.slice(0, 7) + '\nFast-forward\n'
  }
  const loose = await request('gitBranch', meta + dest)
  if (deleting) {
    const packed = await repo.fs.promises.readFile(meta + 'packed-refs', 'utf8')
      .catch(e => { if (e.code === 'ENOENT') return ''; throw e })
    if (!loose || packed.split(/\r?\n/).some(line => line.endsWith(' ' + dest))) throw Error('Cannot delete a packed branch')
    if (oid !== target && !await isDescendent({ ...repo, oid, ancestor: target })) throw Error('Branch is not merged')
    pending.set(meta + dest, null)
    return 'Deleted branch ' + name + '\n'
  }
  if (creating) {
    if (loose) throw Error('Branch already exists')
    pending.set(meta + dest, Buffer.from(oid + '\n'))
    if (cmd === 'branch') return ''
  }
  if (target !== oid) await switchFiles(repo, current, request, pending, oid, target)
  pending.set(meta + 'HEAD', Buffer.from('ref: ' + dest + '\n'))
  return 'Switched to branch ' + name + '\n'
}

// isomorphic-git writes into an overlay. Only the host can publish it after approval.
async function planReset(repo, current, request, pending, options, ref) {
  const args = options.slice()
  const mode = args[0]?.startsWith('-') ? args.shift() : '--mixed'
  if (!['--soft', '--mixed', '--hard'].includes(mode) || args.length > 1 || args[0]?.startsWith('-')) {
    throw Error('Expected git reset [--soft|--mixed|--hard] [commit]')
  }
  const meta = repo.dir + '/.git/'
  await request(mode === '--soft' ? 'gitSoftReset' : mode === '--hard' ? 'gitHardReset' : 'gitMixedReset', meta + 'ORIG_HEAD')
  const head = await resolveRef({ ...repo, ref })
  const spec = args[0] ?? 'HEAD'
  const base = spec.replace(/(?:~\d{1,2}|\^\d{0,2})$/, '')
  if (!/@\{\d+\}$/.test(base) && !['HEAD', 'ORIG_HEAD'].includes(base) && !/^[0-9a-f]{40}$/.test(base)) {
    const branch = base.replace(/^refs\/heads\//, '')
    if ((await listBranches(repo)).includes(branch)) {
      await request('gitWatch', meta + 'refs/heads/' + branch)
    }
  }
  const raw = await revision(repo, spec)
  const { oid: target } = await readCommit({ ...repo, oid: raw })
  if (mode !== '--soft') {
    await restoreFiles(repo, current, request, pending, repo.dir, {
      source: target, staged: true, work: mode === '--hard', paths: ['.'], hard: true,
    })
  }
  pending.set(meta + 'ORIG_HEAD', Buffer.from(head + '\n'))
  if (target !== head) pending.set(meta + ref, Buffer.from(target + '\n'))
  if (mode === '--hard') {
    const { commit } = await readCommit({ ...repo, oid: target })
    return 'HEAD is now at ' + target.slice(0, 7) + ' ' + commit.message.split('\n')[0] + '\n'
  }
  return ''
}

async function planReflogs(repo, request, pending, ref, cmd, options, committed) {
  const meta = repo.dir + '/.git/'
  const zero = '0'.repeat(40)
  const changed = [...pending.keys()].find(path => path.startsWith(meta + 'refs/heads/'))
  const checkout = pending.get(meta + 'HEAD')?.toString().trim().slice(5)
  if (!changed && !checkout && cmd !== 'reset') return
  const config = async path => getConfig({ ...repo, path })
  if (String(await config('core.logAllRefUpdates')).toLowerCase() === 'false') return
  const clean = value => value.replace(/[<>\x00-\x1f]/g, ' ').trim()
  const user = clean(await config('user.name') || 'PocketDSH')
  const email = clean(await config('user.email') || 'pocketdsh@localhost')
  const identity = user + ' <' + email + '> ' + Math.floor(Date.now() / 1000) + ' +0000'
  async function record(path, from, to, message) {
    const file = meta + 'logs/' + path
    await request('gitWatch', file)
    const before = await repo.fs.promises.readFile(file).catch(e => {
      if (e.code === 'ENOENT') return null
      throw e
    })
    if (!to) {
      if (before) pending.set(file, null)
      return
    }
    if (before?.length && before.at(-1) !== 10) throw Error('Incomplete reflog for ' + path)
    const line = from + ' ' + to + ' ' + identity + '\t' + message.replace(/[\x00-\x1f]/g, ' ') + '\n'
    pending.set(file, Buffer.concat([before ?? Buffer.alloc(0), Buffer.from(line)]))
  }
  const next = changed && pending.get(changed)?.toString().trim()
  if (changed && changed !== meta + ref) {
    await record(changed.slice(meta.length), zero, next, 'branch: Created from HEAD')
    if (!checkout) return
  }
  const old = await resolveRef({ ...repo, ref }).catch(e => {
    if (cmd === 'commit' && e.code === 'NotFoundError') return zero
    throw e
  })
  if (checkout) {
    const target = next ?? await resolveRef({ ...repo, ref: checkout })
    await record('HEAD', old, target, 'checkout: moving from ' + ref.slice(11) + ' to ' + checkout.slice(11))
    return
  }
  let message
  if (committed?.reflog) {
    message = committed.reflog
  } else if (committed) {
    const kind = committed.amend ? 'commit (amend)' : old === zero ? 'commit (initial)' : 'commit'
    message = kind + ': ' + committed.subject
  } else if (cmd === 'merge') {
    message = 'merge ' + options.at(-1) + ': Fast-forward'
  } else {
    message = 'reset: moving to ' + (options.find(arg => !arg.startsWith('-')) ?? 'HEAD')
  }
  await record('HEAD', old, next ?? old, message)
  await record(ref, old, next ?? old, message)
}

async function planWrite(repo, args, request, drive, plan, cwd) {
  const { dir, fs: { promises: disk } } = repo
  const meta = dir + '/.git/'
  const pending = new Map()
  const [cmd, ...options] = args
  const branching = ['branch', 'tag', 'switch', 'checkout', 'merge', 'stash', 'reset'].includes(cmd)
  const previous = await sequenceState(repo)
  const side = ['restore', 'checkout'].includes(cmd) && ['--ours', '--theirs'].includes(options[0])
  if (previous && cmd !== previous.kind && cmd !== 'add' && !side) {
    throw Error('Operation in progress. Use git ' + previous.kind + ' --continue or --abort')
  }
  let paths = options.slice()
  if (paths[0] === '--') paths.shift()
  if (cmd === 'add' && paths.length === 1 && paths[0] === '.') {
    paths = await changedFiles(repo, cwd)
    if (previous) {
      const prefix = cwd === dir ? '' : cwd.slice(dir.length + 1) + '/'
      const { conflicts } = await readIndex(repo)
      paths = [...new Set([...paths, ...[...conflicts.keys()].filter(path => path.startsWith(prefix))])]
    }
    if (!paths.length) return ''
  }
  if (cmd === 'add') {
    if (!paths.length || paths.length > 96 || paths.some(path => path.startsWith('-'))) {
      throw Error('Specify 1 to 96 individual repository-relative files')
    }
    paths.forEach(safeFile)
    await rejectNested(repo, paths)
  }
  const commitArgs = cmd === 'commit' ? commitOptions(options) : null
  for (const name of ['index', 'HEAD', 'packed-refs']) await request('gitWatch', meta + name)
  const head = (await disk.readFile(meta + 'HEAD', 'utf8')).trim()
  if (!head.startsWith('ref: refs/heads/')) throw Error('A local branch is required')
  const ref = head.slice(5)
  if (ref.split('/').some(part => !part || part.startsWith('.') || part.endsWith('.lock')) ||
      /[\\\x00-\x20]/.test(ref)) throw Error('Invalid local branch')
  if (commitArgs?.amend) {
    if (!await request('gitAmend', meta + ref)) {
      throw Error('No commit to amend')
    }
  } else {
    await request('gitWatch', meta + ref)
  }
  const fs = { promises: {
    ...disk,
    async lstat(path) { return { ...await disk.lstat(path), mtimeMs: 0 } },
    async readFile(path, options) {
      if (!pending.has(path)) return disk.readFile(path, options)
      const data = pending.get(path)
      return options?.encoding || options === 'utf8' ? data.toString('utf8') : data
    },
    async writeFile(path, value) {
      if (path !== meta + 'index' && !(path.startsWith(meta) && /^objects\/[a-f0-9]{2}\/[a-f0-9]{38}$/.test(path.slice(meta.length)))) return denied()
      pending.set(path, Buffer.from(value))
    },
  } }
  const current = { ...repo, fs }
  let stdout = ''
  let committed
  if (side) {
    stdout = await takeSide(repo, request, pending, options)
  } else if (sequencing.includes(cmd)) {
    const simpleMerge = cmd === 'merge' && !previous &&
      (options[0] === '--ff-only' || (options.length === 1 && !options[0].startsWith('-')))
    stdout = simpleMerge ? await planBranch(repo, current, request, pending, cmd, options, ref) : null
    if (stdout === null) {
      committed = await planSequence(repo, current, request, pending, ref, cmd, options, previous)
      stdout = committed.stdout
    }
  } else if (cmd === 'tag') {
    stdout = await planTag(repo, current, request, pending, options)
  } else if (cmd === 'restore') {
    stdout = ''
    await restoreFiles(repo, current, request, pending, cwd, restoreOptions(options))
  } else if (cmd === 'clean') stdout = await planClean(repo, options, cwd, request, pending)
  else if (cmd === 'reset') stdout = await planReset(repo, current, request, pending, options, ref)
  else if (cmd === 'stash') stdout = await planStash(repo, current, request, pending, options, ref)
  else if (branching) stdout = await planBranch(repo, current, request, pending, cmd, options, ref)
  else if (cmd === 'add') {
    const tracked = new Set(await listFiles(repo))
    for (const filepath of paths) {
      const path = dir + '/' + filepath
      await request('gitStage', path)
      const stat = await disk.stat(path).catch(e => { if (e.code !== 'ENOENT') throw e })
      if (!stat && tracked.has(filepath)) await remove({ ...current, filepath })
      else {
        if (!stat?.isFile()) throw Error('Expected a file: ' + filepath)
        await add({ ...current, filepath })
        if (!tracked.has(filepath) && !(await listFiles(current)).includes(filepath)) throw Error('Ignored file: ' + filepath)
      }
    }
  } else if (commitArgs) {
    committed = await planCommit(current, ref, commitArgs)
    pending.set(meta + ref, Buffer.from(committed.oid + '\n'))
    stdout = '[' + ref.slice(11) + ' ' + committed.oid.slice(0, 7) + '] ' + committed.subject + '\n'
  }
  if (cmd !== 'stash' && cmd !== 'tag') {
    await planReflogs(repo, request, pending, ref, cmd, options, committed)
  }
  const entries = [...pending].map(([path, data]) => ({ path, bytes: data === null ? null : data.toString('base64') }))
  if (entries.length > 128 || [...pending.values()].reduce((n, data) => n + (data?.length ?? 0), 0) > 4194304) throw Error('Git write exceeds 128 entries or 4 MiB')
  if (entries.length) plan.entries = entries
  if (committed?.conflict) plan.conflict = true
  return stdout
}

export function gitCommand(request, dirty, drive, plan) {
  return { name: 'git', execute: async (args, ctx) => {
    try {
      if (dirty() || plan?.entries) throw Error('Run Git in a separate command after saving changes')
      if (args[0] === 'init' && drive) {
        const stdout = await initialize(ctx.cwd, args.slice(1), drive)
        return { exitCode: 0, stdout, stderr: '' }
      }
      const repo = await repository(ctx.cwd, request)
      if (args[0] === 'stash' && args[1] === 'list' && args.length === 2) {
        const { rows } = await stashStack(repo)
        const stdout = rows.reverse().map(({ message }, i) => 'stash@{' + i + '}: ' + message + '\n').join('')
        return { exitCode: 0, stdout, stderr: '' }
      }
      if (args[0] === 'config') return await identity(repo, args.slice(1), plan, request)
      if (args[0] === 'clean' && (!plan || args.slice(1, args.indexOf('--') === -1 ? undefined : args.indexOf('--'))
        .some(arg => arg === '--dry-run' || /^-[dfn]*n[dfn]*$/.test(arg)))) {
        return { exitCode: 0, stdout: await planClean(repo, args.slice(1), ctx.cwd, request), stderr: '' }
      }
      if (plan && (sequencing.includes(args[0]) || ['add', 'clean', 'restore', 'commit', 'switch', 'checkout', 'merge', 'stash', 'reset'].includes(args[0]) ||
          (args[0] === 'tag' && !tagQuery(args.slice(1))) ||
          (args[0] === 'branch' && args.length > 1 && args[1] !== '--show-current'))) {
        const stdout = await planWrite(repo, args, request, drive, plan, ctx.cwd)
        return { exitCode: plan.conflict ? 1 : 0, stdout, stderr: '' }
      }
      if (args[0] === 'diff' || args[0] === 'show') {
        const stdout = await inspectGit(repo, args[0], args.slice(1))
        return { exitCode: 0, stdout, stderr: '' }
      }
      const rows = await run(repo, args)
      return { exitCode: 0, stdout: rows.length ? rows.join('\n') + '\n' : '', stderr: '' }
    } catch (error) {
      return { exitCode: 1, stdout: '', stderr: 'git: ' + error.message + '\n' }
    }
  } }
}
