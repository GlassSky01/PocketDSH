import { Buffer } from 'buffer'
import { fileLimit, outputLimit, sameBytes } from './file-bytes.mjs'

// Synchronous guest APIs work on a bounded copy of the current directory.
// The host checks every write again through the normal script snapshot.
const omitted = new Set(['.git', '.svn', '.hg', '.gradle', '.venv', '__pycache__', 'node_modules'])
const depth = path => path.split('/').length
const validate = path => {
  if (!path || path.startsWith('/') || path.length > 4096 || /[\x00-\x1f\\]/.test(path) ||
      path.split('/').some(p => !p || p === '.' || p === '..' || omitted.has(p.toLowerCase()))) {
    throw Error('Invalid guest path: ' + path)
  }
}

export async function captureFiles(drive, ctx) {
  const { fs } = drive
  const { cwd } = ctx
  if (!['/work', '/home/user/.dsh'].some(root => cwd === root || cwd.startsWith(root + '/'))) {
    throw Error('Run scripts from a granted directory')
  }
  const files = new Map(), directories = new Set(), excluded = new Set()
  let count = 0, size = 0
  async function visit(prefix) {
    if (depth(prefix) > 32) throw Error('Run the command from a smaller directory')
    const entries = await fs.readdirWithFileTypes(cwd + (prefix ? '/' + prefix : ''))
    const leaves = []
    for (const entry of entries) {
      const path = prefix ? prefix + '/' + entry.name : entry.name
      if (omitted.has(entry.name.toLowerCase()) || entry.isSymbolicLink) {
        excluded.add(path)
        continue
      }
      validate(path)
      if (++count > 768) throw Error('Guest snapshot exceeds 768 entries. Run in a smaller directory.')
      if (entry.isDirectory) {
        directories.add(path)
        await visit(path)
      } else leaves.push(path)
    }
    for (let i = 0; i < leaves.length; i += 8) {
      await Promise.all(leaves.slice(i, i + 8).map(async path => {
        const bytes = await drive.guestBytes(cwd + '/' + path)
        if (bytes === null) {
          excluded.add(path)
          return
        }
        size += bytes.byteLength
        if (size > 8388608) throw Error('Guest input exceeds 8 MiB. Run in a smaller directory.')
        files.set(path, bytes)
      }))
    }
  }
  await visit('')

  async function publish(next) {
    const added = [...next.directories].filter(path => !directories.has(path)).sort((a, b) => depth(a) - depth(b))
    const removed = [...directories].filter(path => !next.directories.has(path)).sort((a, b) => depth(b) - depth(a))
    const changes = [...new Set([...files.keys(), ...next.files.keys()])].filter(path => !sameBytes(files.get(path), next.files.get(path)))
    if (added.length + removed.length + changes.length > 96) throw Error('Guest changes exceed 96 entries')
    let saved = 0
    for (const path of [...added, ...removed, ...changes]) {
      validate(path)
      if (excluded.has(path) || [...excluded].some(name => name.startsWith(path + '/') || path.startsWith(name + '/'))) {
        throw Error('Refusing to overwrite a skipped file: ' + path)
      }
      if (files.has(path) && next.directories.has(path) || directories.has(path) && next.files.has(path)) {
        throw Error('File type changes are unsupported: ' + path)
      }
      const bytes = next.files.get(path)
      if (bytes === undefined) continue
      if (!(bytes instanceof Uint8Array) || bytes.byteLength > fileLimit) throw Error('Expected a file up to 2 MiB')
      saved += bytes.byteLength
      if (saved > outputLimit) throw Error('Guest output exceeds 4 MiB')
    }
    for (const path of added) await fs.mkdir(cwd + '/' + path)
    for (const path of changes) {
      const file = cwd + '/' + path
      if (next.files.has(path)) await fs.writeFile(file, next.files.get(path))
      else await fs.rm(file)
    }
    for (const path of removed) await fs.rm(cwd + '/' + path, { recursive: true })
  }

  const env = Object.fromEntries([...ctx.env].filter(([key, value]) =>
    /^[A-Za-z_][a-zA-Z0-9_]*$/.test(key) && value.length <= 2048 && !value.includes('\0')))
  return { files, directories, publish, cwd, env, stdin: Buffer.from(ctx.stdin, 'latin1') }
}
