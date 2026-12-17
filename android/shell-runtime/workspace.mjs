import { InMemoryFs } from 'just-bash/browser'

const parent = path => path.slice(0, path.lastIndexOf('/')) || '/'
const roots = ['/work', '/home/user/.dsh']
const mapped = path => roots.some(root => path === root || path.startsWith(root + '/'))
const listing = new Set(['readdir', 'readdirWithFileTypes'])
const reading = new Set(['readFile', 'readFileBytes', 'readFileBuffer', 'stat', 'lstat'])
const writing = new Set(['writeFile', 'appendFile', 'createExclusive', 'rm'])
const blocked = new Set(['link', 'symlink', 'chmod', 'utimes'])

// Directory entries are names only. Never materialize unrelated binary/large siblings.
export function workspace(request) {
  const memory = new InMemoryFs({}, { maxTotalBytes: 2097152 })
  for (const root of roots) memory.mkdirSync(root, { recursive: true })
  const dirs = new Set(roots)
  const loaded = new Map()
  const originals = new Map()
  const changed = new Set()
  let failure

  async function list(dir) {
    if (!mapped(dir)) return
    if (!roots.includes(dir)) await list(parent(dir))
    if (!dirs.has(dir)) return
    if (!loaded.has(dir)) loaded.set(dir, (async () => {
      const names = await request('list', dir)
      for (const name of names) {
        const path = dir + '/' + name.replace(/\/$/, '')
        if (name.endsWith('/')) {
          dirs.add(path)
          memory.mkdirSync(path, { recursive: true })
        } else memory.writeFileSync(path, '')
      }
    })())
    await loaded.get(dir)
  }

  async function hydrate(path) {
    if (!mapped(path) || dirs.has(path)) return
    if (!originals.has(path)) originals.set(path, (async () => {
      const text = await request('read', path)
      if (text !== null) memory.writeFileSync(path, text)
      return text
    })())
    await originals.get(path)
  }

  async function prepare(method, args) {
    const paths = (method === 'cp' || method === 'mv' ? args.slice(0, 2) : args.slice(0, 1))
      .map(path => memory.resolvePath('/', path))
    for (const path of paths) {
      if (mapped(path)) await list(listing.has(method) ? path : parent(path))
    }
    if (reading.has(method) && (method.startsWith('readFile') || await memory.exists(paths[0]))) await hydrate(paths[0])
    if (blocked.has(method) || (method === 'mkdir' && mapped(paths[0]) && !dirs.has(paths[0]))) {
      throw Error('Use file tools for directory or metadata changes')
    }
    if (writing.has(method) || paths.length === 2) {
      for (const path of paths) {
        if (!mapped(path) || dirs.has(path) || !dirs.has(parent(path))) throw Error('Expected a file in an existing granted directory')
        await hydrate(path)
      }
      if (method !== 'cp') changed.add(paths[0])
      if (paths.length === 2) changed.add(paths[1])
      if (changed.size > 32) throw Error('Too many changes')
    }
  }

  const fs = new Proxy(memory, {
    get(target, key) {
      const fn = target[key]
      if (typeof fn !== 'function') return fn
      if (typeof key !== 'string' || key.endsWith('Sync') || ['resolvePath', 'getAllPaths', 'writeFileLazy'].includes(key)) return fn.bind(target)
      return async (...args) => {
        try { await prepare(key, args) }
        catch (e) { failure = e; throw e }
        return fn.apply(target, args)
      }
    },
  })
  return {
    fs,
    async changes() {
      if (failure) throw failure
      const edits = []
      for (const path of changed) {
        const text = await memory.exists(path) ? await memory.readFile(path, 'utf8') : null
        if (text !== await originals.get(path)) edits.push({ path, text })
      }
      return edits
    },
  }
}
