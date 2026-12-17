import { ConsoleStdout, Directory, File, OpenFile, PreopenDirectory, WASI } from '@bjorn3/browser_wasi_shim'
import { Buffer } from 'buffer'
import { captureFiles } from './guest-files.mjs'

const decoder = new TextDecoder('utf-8', { fatal: true, ignoreBOM: true })
const outputLimit = 2097152

function workspace(snapshot) {
  const root = new Directory([])
  const folders = new Map([['', root]])
  const put = (path, node) => {
    const i = path.lastIndexOf('/')
    const dir = folders.get(i === -1 ? '' : path.slice(0, i))
    dir.contents.set(path.slice(i + 1), node)
  }
  for (const path of snapshot.directories) {
    const node = new Directory([])
    folders.set(path, node)
    put(path, node)
  }
  for (const [path, value] of snapshot.files) put(path, new File(Uint8Array.from(value)))
  return root
}

function resultFiles(root) {
  const files = new Map(), directories = new Set()
  const seen = new Set()
  function visit(dir, prefix) {
    if (seen.has(dir) || prefix.length > 4096) throw Error('Invalid directory tree')
    seen.add(dir)
    for (const [name, entry] of dir.contents) {
      if (files.size + directories.size > 864 || name.includes('/')) throw Error('Too many Python files')
      const path = prefix + name
      if (entry instanceof Directory) {
        directories.add(path)
        visit(entry, path + '/')
      } else if (entry instanceof File) {
        if (entry.data.byteLength > outputLimit) throw Error('Python file exceeds 2 MiB')
        files.set(path, entry.data)
      } else throw Error('Unsupported Python file type')
    }
  }
  visit(root, '')
  return { files, directories }
}

// Start without user site-packages or a startup file. Launch the requested code
// in its own globals. The WASI mounts, not these Python conveniences, delimit IO.
const launcher = String.raw`import os, sys
where = sys.argv[1]
sys.argv = sys.argv[2:]
os.getcwd = lambda: where
os.getcwdb = lambda: where.encode()
sys.modules.update({k:None for k in ('subprocess','socket','multiprocessing','select','_socket')})
if sys.argv[0] == '-m':
    import runpy
    sys.argv.pop(0)
    runpy._run_module_as_main(sys.argv[0])
else:
    if sys.argv[0] == '-c':
        code = sys.argv.pop(1)
        name = '<string>'
    elif sys.argv[0] == '-':
        code = sys.stdin.read()
        name = '<stdin>'
    else:
        name = sys.argv[0]
        with open(name, 'rb') as src:
            code = src.read()
        sys.path.insert(0, os.path.dirname(os.path.abspath(name)))
    scope = {'__name__':'__main__','__package__':None,'__spec__':None,'__builtins__':__builtins__}
    if name != '<string>': scope['__file__'] = name
    exec(compile(code,name,'exec'),scope)
`

function pythonArgs(argv) {
  const args = argv.slice()
  while (['-B', '-u', '-S', '-s'].includes(args[0])) args.shift()
  if (!args.length) return ['-']
  if (['--version', '-V'].includes(args[0])) return ['-c', 'import sys; print("Python",sys.version.split()[0])']
  if (['-m', '-c'].includes(args[0]) && args.length < 2) throw Error('Expected a module or inline Python code')
  if (args[0].startsWith('-') && !['-m', '-c', '-'].includes(args[0])) throw Error('Unsupported Python flag: ' + args[0])
  return args
}

function imports(module, wasi, memory) {
  // No native processes, host descriptors, networking or thread creation.
  const extra = {}
  for (const { module: ns, name } of WebAssembly.Module.imports(module)) {
    if (ns === 'wasix_32v1') extra[name] = () => 52 // ENOSYS
  }
  extra.fd_fdflags_get = (fd, out) => {
    if (!wasi.fds[fd]) return 8
    new DataView(memory.buffer).setUint16(out, 0, true)
    return 0
  }
  extra.fd_fdflags_set = fd => wasi.fds[fd] ? 0 : 8
  const calls = wasi.wasiImport
  // WebView rejects getRandomValues on shared Wasm memory. Keep WebCrypto
  // as the entropy source and copy each bounded chunk into guest memory.
  calls.random_get = (address, length) => {
    const target = new Uint8Array(memory.buffer, address, length)
    for (let offset = 0; offset < target.length; offset += 65536) {
      const bytes = new Uint8Array(Math.min(target.length - offset, 65536))
      target.set(crypto.getRandomValues(bytes), offset)
    }
    return 0
  }
  // Bound guest-initiated file allocations independently of WebAssembly memory.
  let budget = 16 * 1024 * 1024
  function wrap(name, check) {
    const original = calls[name]
    calls[name] = (...args) => check(...args) ? original(...args) : 22 // EFBIG
  }
  wrap('fd_allocate', (_, pos, len) => pos >= 0n && len >= 0n && pos + len <= 2097152n && (budget -= Number(len)) >= 0)
  wrap('fd_filestat_set_size', (_, len) => len >= 0n && len <= 2097152n && (budget -= Number(len)) >= 0)
  wrap('fd_seek', (fd, offset, whence) => {
    const file = wasi.fds[fd]
    if (file?.file?.readonly) return true
    const start = whence === 0 ? 0n : whence === 1 ? (file?.file_pos ?? 0n) : BigInt(file?.file?.data?.length ?? 0)
    return offset + start <= 2097152n
  })
  wrap('fd_write', (fd, vectors, count) => {
    if (count > 1024) return false
    const view = new DataView(memory.buffer)
    for (let i = 0; i < count; i++) budget -= view.getUint32(vectors + i * 8 + 4, true)
    return budget >= 0
  })
  return { env: { memory }, wasix_32v1: extra, wasi: { 'thread-spawn': () => -1 }, wasi_snapshot_preview1: calls }
}

export function pythonCommands(drive, assets) {
  let runtime
  async function execute(argv, ctx) {
    try {
      const args = pythonArgs(argv)
      const snapshot = await captureFiles(drive, ctx)
      runtime ??= Promise.all([assets('python.wasm').then(data => WebAssembly.compile(data)), assets('python315.zip')])
      const [module, library] = await runtime
      const memory = new WebAssembly.Memory({ initial: 640, maximum: 2048, shared: true })
      const home = new Directory([['lib', new Directory([
        ['python315.zip', new File(new Uint8Array(library), { readonly: true })],
        ['python3.15', new Directory([['lib-dynload', new Directory([])]])],
      ])]])
      const root = workspace(snapshot)
      const out = [], err = []
      let size = 0
      const sink = dest => new ConsoleStdout(data => {
        size += data.byteLength
        if (size > outputLimit) throw Error('Python output exceeds 2 MiB')
        dest.push(Buffer.from(data))
      })
      const env = Object.entries(snapshot.env).filter(([name]) => !name.startsWith('PYTHON') && !['PATH', 'HOME', 'PWD'].includes(name))
        .map(([name, value]) => name + '=' + value)
      env.push('PYTHONHOME=/python', 'PYTHONUTF8=1', 'PYTHONPATH=' + snapshot.cwd + ':' + snapshot.cwd + '/lib',
        'PATH=/bin', 'PWD=' + snapshot.cwd, 'HOME=' + snapshot.cwd)
      const wasi = new WASI(['python3', '-BSu', '-c', launcher, snapshot.cwd, ...args], env, [
        new OpenFile(new File(snapshot.stdin, { readonly: true })), sink(out), sink(err),
        new PreopenDirectory('/python', home.contents), new PreopenDirectory(snapshot.cwd, root.contents),
        new PreopenDirectory('/', root.contents), new PreopenDirectory('/tmp', []),
      ], { debug: false })
      const guest = new WebAssembly.Instance(module, imports(module, wasi, memory))
      const exitCode = wasi.start(guest)
      if (exitCode === 0) await snapshot.publish(resultFiles(root))
      const bytes = Buffer.concat(out)
      const stderr = Buffer.concat(err).toString('utf8')
      try {
        return { exitCode, stdout: decoder.decode(bytes), stderr }
      } catch {
        return { exitCode, stdout: bytes.toString('latin1'), stdoutKind: 'bytes', stderr }
      }
    } catch (error) {
      return { exitCode: 1, stdout: '', stderr: 'python: ' + error.message + '\n' }
    }
  }
  return ['python', 'python3'].map(name => ({ name, execute }))
}
