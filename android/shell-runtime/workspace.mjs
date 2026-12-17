import { InMemoryFs } from 'just-bash/browser'
import { encodeFile, decodeFile, sameBytes, outputLimit } from './file-bytes.mjs'

const parent = path => path.slice(0, path.lastIndexOf('/')) || '/'
const roots = ['/work', '/home/user/.dsh']
const mapped = path => roots.some(root => path === root || path.startsWith(root + '/'))
const listing = new Set(['readdir', 'readdirWithFileTypes'])
const reading = new Set(['readFile', 'readFileBytes', 'readFileBuffer', 'stat', 'lstat'])
const writing = new Set(['writeFile', 'appendFile', 'createExclusive', 'rm'])
const blocked = new Set(['link', 'symlink', 'chmod', 'utimes'])

// Directory entries are names only. Never materialize unrelated binary/large siblings.
export function workspace(request) {
  const memory = new InMemoryFs({}, { maxTotalBytes: 12582912 })
  for (const root of roots) memory.mkdirSync(root, { recursive: true })
  const dirs = new Set(roots)
  const loaded = new Map()
  const originals = new Map()
  const changed = new Set()
  const directoryChanges = new Map()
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

  async function load(path, value) {
    if (value === null) return null
    const bytes = decodeFile(value)
    memory.writeFileSync(path, bytes.slice())
    // Virtual permission only. Android document providers have no executable bit.
    if (typeof value === 'string' && (/\.(?:ba)?sh$/.test(path) || /^#![^\n]*\b(?:ba)?sh(?:\s|$)/.test(value))) {
      await memory.chmod(path, 0o755)
    }
    return bytes
  }

  async function hydrate(path) {
    if (!mapped(path) || dirs.has(path)) return
    if (!originals.has(path)) originals.set(path, Promise.resolve(request('read', path)).then(value => load(path, value)))
    await originals.get(path)
  }

  function limit() {
    if (changed.size + directoryChanges.size > 96) throw Error('Too many changes')
  }

  async function directory(path) {
    if (!mapped(path) || roots.includes(path) || changed.has(path)) throw Error('Invalid directory change')
    if (!directoryChanges.has(path)) {
      directoryChanges.set(path, dirs.has(path))
      limit()
      await request('directory', path)
    }
  }

  // Snapshot every affected entry before a tree mutation. Never delete an unseen child.
  async function tree(path, dest) {
    await directory(path)
    await list(path)
    if (dest) await directory(dest)
    for (const leaf of await memory.readdir(path)) {
      const src = path + '/' + leaf
      const next = dest && dest + '/' + leaf
      if (dirs.has(src)) await tree(src, next)
      else {
        for (const file of next ? [src, next] : [src]) {
          changed.add(file)
          limit()
          await hydrate(file)
        }
      }
    }
  }

  async function prepare(method, args) {
    const paths = (method === 'cp' || method === 'mv' ? args.slice(0, 2) : args.slice(0, 1))
      .map(path => memory.resolvePath('/', path))
    for (const path of paths) {
      if (mapped(path)) await list(listing.has(method) ? path : parent(path))
    }
    if (reading.has(method) && (method.startsWith('readFile') || await memory.exists(paths[0]))) await hydrate(paths[0])
    const [src, dest] = paths
    if (blocked.has(method)) throw Error('Metadata changes unavailable')
    if (method === 'mkdir') {
      if (!mapped(src)) throw Error('Outside granted folders')
      for (let path = src; !dirs.has(path); path = parent(path)) await directory(path)
      return
    }
    if ((method === 'rm' || method === 'mv') && dirs.has(src)) {
      if (dest && (!dirs.has(parent(dest)) || await memory.exists(dest) ||
          dest.startsWith(src + '/') || !roots.some(root => src.startsWith(root + '/') && dest.startsWith(root + '/')))) {
        throw Error('Move to a new directory within one grant')
      }
      await tree(src, dest)
      return
    }
    if (writing.has(method) || paths.length === 2) {
      for (const path of paths) {
        if (!mapped(path) || dirs.has(path) || !dirs.has(parent(path))) throw Error('Expected a file in an existing granted directory')
        await hydrate(path)
      }
      if (method !== 'cp') changed.add(paths[0])
      if (paths.length === 2) changed.add(paths[1])
      limit()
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
        const result = await fn.apply(target, args)
        if (['mkdir', 'rm', 'mv'].includes(key)) {
          for (const path of directoryChanges.keys()) {
            if (await memory.exists(path)) {
              dirs.add(path)
              loaded.set(path, Promise.resolve())
            } else dirs.delete(path)
          }
        }
        return result
      }
    },
  })
  return {
    fs,
    async guestBytes(path) {
      if (!mapped(path)) throw Error('Not a granted input')
      await list(parent(path))
      if (dirs.has(path)) throw Error('Not a granted input')
      if (!originals.has(path)) {
        const value = await request('readOptional', path)
        if (value === false || value === null) return null
        originals.set(path, load(path, value))
      }
      await originals.get(path)
      return Uint8Array.from(await memory.readFileBuffer(path))
    },
    dirty: () => changed.size > 0 || directoryChanges.size > 0,
    async changes() {
      if (failure) throw failure
      const edits = []
      for (const [path, before] of directoryChanges) {
        const directory = dirs.has(path)
        if (before !== directory) edits.push({ path, directory })
      }
      let saved = 0
      for (const path of changed) {
        const bytes = await memory.exists(path) ? await memory.readFileBuffer(path) : null
        if (sameBytes(bytes, await originals.get(path))) continue
        saved += bytes?.length ?? 0
        if (saved > outputLimit) throw Error('Script changes exceed 4 MiB')
        const value = bytes === null ? null : encodeFile(bytes)
        edits.push(typeof value === 'object' && value !== null ? { path, ...value } : { path, text: value })
      }
      return edits
    },
  }
}
