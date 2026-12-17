import { inspectGit, stagedBlob } from './git-diff.mjs'
import { Buffer } from 'buffer'
import { add, commit, getConfig, remove, resetIndex, currentBranch, listBranches, listFiles, log, resolveRef, statusMatrix } from 'isomorphic-git'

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
    return { mode: folder ? 0o40755 : 0o100644, size: -1, ctimeMs: 0, mtimeMs: 0,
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
  throw Error('Supported read-only Git commands: status --short, branch, rev-parse HEAD, ls-files, log --oneline, diff, show')
}

// isomorphic-git writes into an overlay. Only the host can publish it after approval.
async function planWrite(repo, args, request, drive, plan) {
  const { dir, fs: { promises: disk } } = repo
  const meta = dir + '/.git/'
  const pending = new Map()
  const [cmd, ...options] = args
  const paths = options.slice()
  const staged = cmd === 'restore' && paths[0] === '--staged'
  if (staged) paths.shift()
  if (paths[0] === '--') paths.shift()
  if (cmd !== 'commit' && (!paths.length || paths.length > 32 || paths.some(path =>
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
  if (cmd === 'add') {
    const tracked = new Set(await listFiles(repo))
    for (const filepath of paths) {
      const path = dir + '/' + filepath
      await request('gitWatch', path)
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
  const entries = [...pending].map(([path, data]) => ({ path, bytes: data.toString('base64') }))
  if (entries.length > 32 || entries.reduce((n, e) => n + e.bytes.length, 0) > 1398104) throw Error('Git write exceeds 32 entries or 1 MiB')
  plan.entries = entries
  return stdout
}

export function gitCommand(request, dirty, drive, plan) {
  return { name: 'git', execute: async (args, ctx) => {
    try {
      if (dirty() || plan?.entries) throw Error('Run Git in a separate command after saving changes')
      const repo = await repository(ctx.cwd, request)
      if (plan && ['add', 'restore', 'commit'].includes(args[0])) {
        const stdout = await planWrite(repo, args, request, drive, plan)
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
