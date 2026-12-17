import { inspectGit, stagedBlob } from './git-diff.mjs'
import { Buffer } from 'buffer'
import { isDescendent, readBlob, STAGE, TREE, walk, add, commit, getConfig, init, setConfig, remove, resetIndex, currentBranch, listBranches, listFiles, log, resolveRef, statusMatrix } from 'isomorphic-git'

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
      if (await type(path) !== 'file') missing()
      if (!files.has(path)) files.set(path, request('gitRead', path).then(value => Buffer.from(value, 'base64')))
      const data = await files.get(path)
      const encoding = typeof options === 'string' ? options : options?.encoding
      return encoding ? data.toString(encoding) : data
    },
  }
  return { dir, fs: { promises }, cache: {} }
}

function shortStatus([path, head, work, index]) {
  if (!head && !index) return '?? ' + path
  const code = (a, b) => a === b ? ' ' : !a ? 'A' : !b ? 'D' : 'M'
  const xy = code(head, index) + code(index, work)
  return xy === '  ' ? '' : xy + ' ' + path
}

async function run(repo, [cmd, ...args]) {
  const flags = args.join(' ')
  if (cmd === 'branch' && ['', '--show-current'].includes(flags)) {
    const branch = await currentBranch(repo)
    if (flags) return branch ? [branch] : []
    return (await listBranches(repo)).map(name => (branch === name ? '* ' : '  ') + name)
  }
  if (cmd === 'rev-parse' && ['HEAD', '--short HEAD', '--abbrev-ref HEAD', '--show-toplevel'].includes(flags)) {
    if (flags === '--show-toplevel') return [repo.dir]
    if (flags === '--abbrev-ref HEAD') return [await currentBranch(repo) || 'HEAD']
    const oid = await resolveRef({ ...repo, ref: 'HEAD' })
    return [flags.startsWith('--short') ? oid.slice(0, 7) : oid]
  }
  if (cmd === 'ls-files' && !flags) return listFiles(repo)
  if (cmd === 'status' && ['', '--short', '-s', '--porcelain'].includes(flags)) {
    const rows = await statusMatrix({ ...repo, refresh: false })
    return rows.map(shortStatus).filter(Boolean).sort((a, b) => Number(a.startsWith('??')) - Number(b.startsWith('??')))
  }
  if (cmd === 'log') {
    const count = args.filter(arg => arg !== '--oneline').join(' ')
    const match = /^(?:-n ?|-)([1-9]\d?)$/.exec(count)
    if (count && !match) throw Error('Expected git log --oneline [-n 1..99]')
    const commits = await log({ ...repo, depth: match ? Number(match[1]) : 10 })
    return commits.map(({ oid, commit }) => oid.slice(0, 7) + ' ' + commit.message.split('\n')[0])
  }
  throw Error('Supported local Git commands: init, config, status, branch, switch, merge, rev-parse, ls-files, log, diff, show, add, restore, commit')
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
  const rows = await statusMatrix({ ...repo, refresh: false, filepaths: [scope || '.'] })
  const paths = rows.filter(([path, , work, stage]) => work !== stage &&
    (!scope || path.startsWith(scope + '/'))).map(([path]) => path)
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
  return paths
}

async function switchFiles(repo, current, request, pending, head, target) {
  const { dir, fs: { promises: disk } } = repo
  const changes = await walk({ ...repo, trees: [TREE({ ref: head }), TREE({ ref: target }), STAGE()],
    map: async (path, [before, after, index]) => {
      if (path === '.') return
      const [a, b] = await Promise.all([before?.oid(), after?.oid()])
      if (a === b && await before?.mode() === await after?.mode()) return null
      const types = await Promise.all([before?.type(), after?.type()])
      if (types.every(type => !type || type === 'tree')) return
      if (types.some(type => type && type !== 'blob') ||
          [await before?.mode(), await after?.mode()].some(mode => mode && mode !== 0o100644)) {
        throw Error('Unsupported type or mode change: ' + path)
      }
      if (path.split('/').some(p => !p || ['.', '..', '.git'].includes(p.toLowerCase())) || /[\\\x00-\x1f]/.test(path)) {
        throw Error('Unsupported repository path')
      }
      if (a !== await index?.oid() || await before?.mode() !== await index?.mode()) {
        throw Error('Staged changes would be overwritten: ' + path)
      }
      return { path, a, b }
    },
  })
  if (changes.length > 30) throw Error('Switch exceeds 30 changed files')
  for (const { path, a, b } of changes) {
    const file = dir + '/' + path
    const exists = await request('gitCheckout', file)
    if (a ? !exists || !Buffer.from((await readBlob({ ...repo, oid: a })).blob).equals(await disk.readFile(file)) : exists) {
      throw Error('Local changes would be overwritten: ' + path)
    }
    pending.set(file, b ? Buffer.from((await readBlob({ ...repo, oid: b })).blob) : null)
    await resetIndex({ fs: current.fs, cache: current.cache, gitdir: dir + '/.git', ref: target, filepath: path })
  }
}

async function planBranch(repo, current, request, pending, cmd, options, ref) {
  const meta = repo.dir + '/.git/'
  const merging = cmd === 'merge'
  if (merging && options[0] === '--ff-only') options = options.slice(1)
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
  const loose = await request(merging ? 'gitMerge' : 'gitBranch', meta + dest)
  const target = creating ? oid : await resolveRef({ ...repo, ref: dest })
  if (merging) {
    if (oid === target || await isDescendent({ ...repo, oid, ancestor: target })) return 'Already up to date.\n'
    if (!await isDescendent({ ...repo, oid: target, ancestor: oid })) {
      throw Error('Branches have diverged. Only fast-forward merges are supported.')
    }
    await switchFiles(repo, current, request, pending, oid, target)
    pending.set(meta + ref, Buffer.from(target + '\n'))
    return 'Updating ' + oid.slice(0, 7) + '..' + target.slice(0, 7) + '\nFast-forward\n'
  }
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
async function planWrite(repo, args, request, drive, plan, cwd) {
  const { dir, fs: { promises: disk } } = repo
  const meta = dir + '/.git/'
  const pending = new Map()
  const [cmd, ...options] = args
  const branching = ['branch', 'switch', 'checkout', 'merge'].includes(cmd)
  let paths = options.slice()
  const staged = cmd === 'restore' && paths[0] === '--staged'
  if (staged) paths.shift()
  if (paths[0] === '--') paths.shift()
  if (cmd === 'add' && paths.length === 1 && paths[0] === '.') {
    paths = await changedFiles(repo, cwd)
    if (!paths.length) return ''
  }
  if (!branching && cmd !== 'commit' && (!paths.length || paths.length > 32 || paths.some(path =>
    path.startsWith('-') || /[\\*?\x00-\x1f]/.test(path) ||
    path.split('/').some(part => !part || ['.', '..', '.git'].includes(part.toLowerCase()))))) {
    throw Error('Specify 1 to 32 individual repository-relative files')
  }
  if (cmd === 'commit' && (options.length !== 2 || options[0] !== '-m' || !options[1].trim())) {
    throw Error('Expected git commit -m "message"')
  }
  for (const name of ['index', 'HEAD', 'packed-refs']) await request('gitWatch', meta + name)
  const head = (await disk.readFile(meta + 'HEAD', 'utf8')).trim()
  if (!head.startsWith('ref: refs/heads/')) throw Error('A local branch is required')
  const ref = head.slice(5)
  if (ref.split('/').some(part => !part || part.startsWith('.') || part.endsWith('.lock')) ||
      /[\\\x00-\x20]/.test(ref)) throw Error('Invalid local branch')
  await request('gitWatch', meta + ref)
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
  if (branching) stdout = await planBranch(repo, current, request, pending, cmd, options, ref)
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
  } else if (cmd === 'restore') {
    if (staged) {
      for (const filepath of paths) await resetIndex({ ...current, filepath })
    } else {
      const restored = []
      for (const filepath of paths) {
        const { blob } = await stagedBlob(repo, filepath)
        if (blob.includes(0) || blob.length > 131072) throw Error('Restore supports UTF-8 text up to 128 KiB')
        restored.push([dir + '/' + filepath, new TextDecoder('utf-8', { fatal: true, ignoreBOM: true }).decode(blob)])
      }
      for (const [path, value] of restored) await drive.fs.writeFile(path, value)
      return ''
    }
  } else {
    const name = await getConfig({ ...repo, path: 'user.name' })
    const email = await getConfig({ ...repo, path: 'user.email' })
    if (!name || !email) throw Error('Set user.name and user.email in the local repository config first')
    const oid = await commit({ ...current, author: { name, email }, message: options[1], disallowEmpty: true, noUpdateBranch: true })
    pending.set(meta + ref, Buffer.from(oid + '\n'))
    stdout = '[' + ref.slice(11) + ' ' + oid.slice(0, 7) + '] ' + options[1].split('\n')[0] + '\n'
  }
  const entries = [...pending].map(([path, data]) => ({ path, bytes: data === null ? null : data.toString('base64') }))
  if (entries.length > 32 || entries.reduce((n, e) => n + (e.bytes?.length ?? 0), 0) > 1398104) throw Error('Git write exceeds 32 entries or 1 MiB')
  plan.entries = entries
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
      if (args[0] === 'config') return await identity(repo, args.slice(1), plan, request)
      if (plan && (['add', 'restore', 'commit', 'switch', 'checkout', 'merge'].includes(args[0]) ||
          (args[0] === 'branch' && args.length > 1 && args[1] !== '--show-current'))) {
        const stdout = await planWrite(repo, args, request, drive, plan, ctx.cwd)
        return { exitCode: 0, stdout, stderr: '' }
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
