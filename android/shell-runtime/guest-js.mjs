import variant from '@jitl/quickjs-singlefile-browser-release-sync'
import { newQuickJSWASMModuleFromVariant } from 'quickjs-emscripten-core'
import { captureFiles } from './guest-files.mjs'

// This function is serialized and evaluated exclusively by QuickJS. The guest
// receives a JSON copy, with no WebView/global/Android object references.
function javascriptMain(input) {
  const { argv, cwd, env, stdin } = input
  const files = new Map(input.files)
  const folders = new Set(['', ...input.directories])
  const cache = new Map()
  let stdout = '', stderr = '', exitCode = 0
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
    const text = items.map(x => typeof x === 'object' && x !== null ? JSON.stringify(x) : String(x)).join(' ')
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
  const read = file => {
    if (file === 0) return stdin
    const path = pathOf(file)
    if (!files.has(path)) throw Error('No such file: ' + file)
    return files.get(path)
  }
  function write(file, value, append = false) {
    const path = pathOf(file)
    if (!path || folders.has(path) || !folders.has(parent(path))) throw Error('Expected a file in a directory')
    files.set(path, (append ? files.get(path) ?? '' : '') + String(value))
  }
  const fs = {
    readFileSync: read,
    writeFileSync: (path, text) => write(path, text),
    appendFileSync: (path, text) => write(path, text, true),
    existsSync: file => files.has(pathOf(file)) || folders.has(pathOf(file)),
    statSync: file => {
      const path = pathOf(file)
      if (!fs.existsSync(file)) throw Error('No such entry')
      return { isFile: () => files.has(path), isDirectory: () => folders.has(path), size: files.get(path)?.length ?? 0 }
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
    unlinkSync: file => { if (!files.delete(pathOf(file))) throw Error('No such file') },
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
    const dir = parent(path)
    const load = name => {
      if (name === 'fs' || name === 'node:fs') return fs
      if (name === 'path' || name === 'node:path') return paths
      if (!name.startsWith('.') && !name.startsWith('/')) throw Error('Only fs, path and local modules are available: ' + name)
      const key = pathOf(name, dir)
      const target = [key, key + '.js', key + '.json', key + '/index.js'].find(item => files.has(item))
      if (!target) throw Error('Module not found: ' + name)
      if (cache.has(target)) return cache.get(target).exports
      const imported = { exports: {} }
      cache.set(target, imported)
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
  return JSON.stringify({ exitCode, stdout, stderr, files: [...files], directories: [...folders] })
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
      const payload = JSON.stringify({ argv: args, cwd: snapshot.cwd, stdin: snapshot.stdin, env: snapshot.env,
        files: [...snapshot.files], directories: [...snapshot.directories] })
      const payloadHandle = vm.newString(payload)
      vm.setProp(vm.global, 'guestInput', payloadHandle)
      payloadHandle.dispose()
      const result = vm.evalCode('(' + javascriptMain.toString() + ')(JSON.parse(guestInput))', 'script.js')
      if (result.error) {
        const error = vm.dump(result.error)
        result.error.dispose()
        throw Error(error?.message || String(error))
      }
      const raw = vm.getString(result.value)
      result.value.dispose()
      const { files, directories, stdout, stderr, exitCode } = JSON.parse(raw)
      if (!Number.isInteger(exitCode) || typeof stdout !== 'string' || typeof stderr !== 'string') throw Error('Invalid script result')
      if (exitCode === 0) await snapshot.publish({ files: new Map(files), directories: new Set(directories) })
      return { exitCode, stdout, stderr }
    } catch (error) {
      return { exitCode: 1, stdout: '', stderr: 'js: ' + error.message + '\n' }
    } finally {
      vm?.dispose()
    }
  }
  return ['js', 'node', 'js-exec'].map(name => ({ name, execute }))
}
