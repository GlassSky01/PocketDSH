import variant from '@jitl/quickjs-singlefile-browser-release-sync'
import { newQuickJSWASMModuleFromVariant } from 'quickjs-emscripten-core'
import { captureFiles } from './guest-files.mjs'
import { decodeFile, encodeFile } from './file-bytes.mjs'
import guestBuffer from './guest-buffer.mjs'

// This function is serialized and evaluated exclusively by QuickJS. The guest
// receives a JSON copy, with no WebView/global/Android object references.
function javascriptMain(input) {
  const { argv, cwd, env, stdin } = input
  const Buffer = globalThis.Buffer
  const files = new Map(input.files)
  const dirty = new Set()
  const folders = new Set(['', ...input.directories])
  const cache = new Map()
  let stdout = '', stderr = '', exitCode = 0, stdoutKind = 'text'
  const stopped = {}
  function pathOf(path, base = '') {
    if (typeof path !== 'string' || path.includes('\0') || path.includes('\\')) throw Error('Invalid file path')
    if (path === cwd) return ''
    if (path.startsWith('/')) {
      if (!path.startsWith(cwd + '/')) throw Error('Outside current directory')
      path = path.slice(cwd.length + 1)
      base = ''
    }
    const parts = base ? base.split('/') : []
    for (const part of path.split('/')) {
      if (!part || part === '.') continue
      if (part !== '..') parts.push(part)
      else if (parts.length) parts.pop()
      else throw Error('Outside current directory')
    }
    return parts.join('/')
  }
  const parent = path => path.includes('/') ? path.slice(0, path.lastIndexOf('/')) : ''
  const baseName = path => path.slice(path.lastIndexOf('/') + 1)
  const absolute = path => cwd + (path ? '/' + path : '')
  function output(items, error) {
    let text
    if (!error && items.length === 1 && ArrayBuffer.isView(items[0])) {
      const view = items[0]
      if (stdoutKind === 'text') stdout = Buffer.from(stdout).toString('latin1')
      stdoutKind = 'bytes'
      text = Buffer.from(view.buffer, view.byteOffset, view.byteLength).toString('latin1')
    } else {
      text = items.map(x => typeof x === 'object' && x !== null ? JSON.stringify(x) : String(x)).join(' ')
      if (!error && stdoutKind === 'bytes') text = Buffer.from(text).toString('latin1')
    }
    if (stdout.length + stderr.length + text.length > 2097152) throw Error('JavaScript output limit')
    if (error) stderr += text
    else stdout += text
  }
  const log = (...items) => output([items.map(x => typeof x === 'string' ? x : JSON.stringify(x) ?? String(x)).join(' ') + '\n'])
  const warn = (...items) => output([items.map(String).join(' ') + '\n'], true)
  globalThis.console = { log, info: log, error: warn, warn }
  globalThis.print = log
  globalThis.process = { argv: ['node', ...argv], env, cwd: () => cwd, exitCode: 0,
    stdout: { write: text => output([text]) }, stderr: { write: text => output([text], true) },
    exit: code => { process.exitCode = Number(code ?? 0); throw stopped } }
  const toBuffer = value => typeof value === 'string' ? Buffer.from(value) : Buffer.from(value.bytes, 'base64')
  const encoding = options => options && typeof options === 'object' ? options.encoding : options
  const read = (file, options) => {
    const value = file === 0 ? stdin : files.get(pathOf(file))
    if (value === undefined) throw Error('No such file: ' + file)
    const type = encoding(options)
    // Keep default text and stdin reads compatible. Explicit null or 'buffer'
    // always gives a byte copy, even when the file happens to be valid UTF-8.
    if (type === undefined && typeof value === 'string') return value
    const bytes = toBuffer(value)
    return type == null || type === 'buffer' ? bytes : bytes.toString(type)
  }
  function write(file, value, options, append = false) {
    const path = pathOf(file)
    if (!path || folders.has(path) || !folders.has(parent(path))) throw Error('Expected a file in a directory')
    const type = encoding(options)
    const prior = append ? files.get(path) : undefined
    if (typeof value === 'string' && (type == null || /^utf-?8$/i.test(type)) &&
        (prior === undefined || typeof prior === 'string')) {
      const text = (prior ?? '') + value
      if (Buffer.byteLength(text) > 2097152) throw Error('File exceeds 2 MiB')
      files.set(path, text)
    } else {
      let bytes
      if (typeof value === 'string') bytes = Buffer.from(value, type || 'utf8')
      else if (ArrayBuffer.isView(value)) bytes = Buffer.from(value.buffer, value.byteOffset, value.byteLength)
      else if (value instanceof ArrayBuffer) bytes = Buffer.from(value)
      else throw Error('Expected text, Buffer or an array of bytes')
      if (prior !== undefined) bytes = Buffer.concat([toBuffer(prior), bytes])
      if (bytes.length > 2097152) throw Error('File exceeds 2 MiB')
      files.set(path, { bytes: bytes.toString('base64') })
    }
    dirty.add(path)
  }
  const fs = {
    readFileSync: read,
    writeFileSync: (path, data, options) => write(path, data, options),
    appendFileSync: (path, data, options) => write(path, data, options, true),
    copyFileSync: (from, to) => write(to, read(from)),
    existsSync: file => files.has(pathOf(file)) || folders.has(pathOf(file)),
    statSync: file => {
      const path = pathOf(file)
      if (!fs.existsSync(file)) throw Error('No such entry')
      return { isFile: () => files.has(path), isDirectory: () => folders.has(path), size: files.has(path) ? toBuffer(files.get(path)).length : 0 }
    },
    readdirSync: file => {
      const path = pathOf(file)
      if (!folders.has(path)) throw Error('No such directory')
      return [...files.keys(), ...folders].filter(name => name && parent(name) === path).map(baseName).sort()
    },
    mkdirSync: (file, opts) => {
      const path = pathOf(file)
      if (!folders.has(parent(path)) && opts?.recursive) fs.mkdirSync(parent(path), opts)
      if (!folders.has(parent(path)) || files.has(path)) throw Error('Directory unavailable')
      folders.add(path)
    },
    unlinkSync: file => {
      const path = pathOf(file)
      if (!files.delete(path)) throw Error('No such file')
      dirty.add(path)
    },
    renameSync: (from, to) => {
      if (pathOf(from) === pathOf(to)) return
      write(to, read(from))
      fs.unlinkSync(from)
    },
  }
  const paths = {
    join: (...args) => {
      const path = pathOf(args.join('/'))
      return args[0]?.startsWith('/') ? absolute(path) : path || '.'
    },
    dirname: path => parent(path) || '.',
    basename: baseName,
    extname: path => /\.[^./]+$/.exec(path)?.[0] ?? '',
    resolve: (...args) => absolute(pathOf(args.join('/'))),
    sep: '/',
  }
  function execute(code, path, module) {
    if (typeof code !== 'string') throw Error('Expected a UTF-8 module')
    const dir = parent(path)
    const load = name => {
      if (name === 'fs' || name === 'node:fs') return fs
      if (name === 'path' || name === 'node:path') return paths
      if (name === 'buffer' || name === 'node:buffer') return { Buffer }
      if (!name.startsWith('.') && !name.startsWith('/')) throw Error('Only fs, path, buffer and local modules are available: ' + name)
      const key = pathOf(name, dir)
      const target = [key, key + '.js', key + '.json', key + '/index.js'].find(item => files.has(item))
      if (!target) throw Error('Module not found: ' + name)
      if (cache.has(target)) return cache.get(target).exports
      const imported = { exports: {} }
      cache.set(target, imported)
      if (typeof files.get(target) !== 'string') throw Error('Expected a UTF-8 module')
      if (target.endsWith('.json')) imported.exports = JSON.parse(files.get(target))
      else execute(files.get(target), target, imported)
      return imported.exports
    }
    const run = new Function('module', 'exports', 'require', '__filename', '__dirname', code.replace(/^#!.*\n/, ''))
    run(module, module.exports, load, absolute(path), absolute(dir))
  }
  try {
    let code, path
    if (argv[0] === '-e' || argv[0] === '--eval') {
      if (argv.length < 2) throw Error('Expected JavaScript code')
      code = argv[1]
      path = '[eval]'
      process.argv.splice(1, 2)
    } else if (argv.length && argv[0] !== '-') {
      path = pathOf(argv[0])
      code = read(path)
      process.argv[1] = absolute(path)
    } else {
      code = stdin
      path = '[stdin]'
    }
    const module = { exports: {} }
    cache.set(path, module)
    execute(code, path, module)
  } catch (error) {
    if (error !== stopped) throw error
  }
  exitCode = Number(process.exitCode)
  folders.delete('')
  return JSON.stringify({ exitCode, stdout, stdoutKind, stderr, files: [...dirty].map(path => [path, files.get(path) ?? null]), directories: [...folders] })
}

export function javascriptCommands(drive) {
  let engine
  async function execute(args, ctx) {
    let vm
    try {
      const snapshot = await captureFiles(drive, ctx)
      engine ??= newQuickJSWASMModuleFromVariant(variant)
      vm = (await engine).newContext()
      vm.runtime.setMemoryLimit(67108864)
      vm.runtime.setMaxStackSize(512 * 1024)
      const deadline = Date.now() + 10000
      vm.runtime.setInterruptHandler(() => Date.now() > deadline)
      const payload = JSON.stringify({ argv: args, cwd: snapshot.cwd, stdin: encodeFile(snapshot.stdin), env: snapshot.env,
        files: [...snapshot.files].map(([path, bytes]) => [path, encodeFile(bytes)]), directories: [...snapshot.directories] })
      const payloadHandle = vm.newString(payload)
      vm.setProp(vm.global, 'guestInput', payloadHandle)
      payloadHandle.dispose()
      const result = vm.evalCode(guestBuffer + '\n;(' + javascriptMain.toString() + ')(JSON.parse(guestInput))', 'script.js')
      if (result.error) {
        const error = vm.dump(result.error)
        result.error.dispose()
        throw Error(error?.message || String(error))
      }
      const raw = vm.getString(result.value)
      result.value.dispose()
      const { files, directories, stdout, stdoutKind, stderr, exitCode } = JSON.parse(raw)
      if (!Number.isInteger(exitCode) || typeof stdout !== 'string' || typeof stderr !== 'string') throw Error('Invalid script result')
      if (exitCode === 0) {
        const next = new Map(snapshot.files)
        for (const [path, value] of files) {
          if (value === null) next.delete(path)
          else next.set(path, decodeFile(value))
        }
        await snapshot.publish({ files: next, directories: new Set(directories) })
      }
      return { exitCode, stdout, stdoutKind, stderr }
    } catch (error) {
      return { exitCode: 1, stdout: '', stderr: 'js: ' + error.message + '\n' }
    } finally {
      vm?.dispose()
    }
  }
  return ['js', 'node', 'js-exec'].map(name => ({ name, execute }))
}
