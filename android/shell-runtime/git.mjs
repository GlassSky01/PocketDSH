import { Buffer } from 'buffer'
import { currentBranch, listBranches, listFiles, log, resolveRef, statusMatrix } from 'isomorphic-git'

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
  throw Error('Supported read-only Git commands: status --short, branch, rev-parse HEAD, ls-files, log --oneline')
}

export function gitCommand(request, dirty) {
  return { name: 'git', execute: async (args, ctx) => {
    try {
      if (dirty()) throw Error('Run Git in a separate command after saving changes')
      const rows = await run(await repository(ctx.cwd, request), args)
      return { exitCode: 0, stdout: rows.length ? rows.join('\n') + '\n' : '', stderr: '' }
    } catch (error) {
      return { exitCode: 1, stdout: '', stderr: 'git: ' + error.message + '\n' }
    }
  } }
}
