import { Bash } from 'just-bash/browser'

const create = files => new Bash({
  cwd: '/work',
  files,
  commands: ['echo', 'printf', 'cat', 'cp', 'mv', 'grep', 'sed', 'sort', 'wc', 'head', 'tail', 'ls', 'rm', 'awk', 'tr', 'cut', 'uniq', 'find', 'diff'],
  executionLimits: { maxFileSystemBytes: 2097152, maxLoopIterations: 500, maxCommandCount: 3000, maxCallDepth: 20, maxOutputSize: 65536, maxStringLength: 262144, maxArrayElements: 4096, maxBraceExpansionResults: 512 },
})

async function run({ command, files }) {
  const sh = create(files)
  await sh.fs.mkdir('/work', { recursive: true })
  const existing = new Set(sh.fs.getAllPaths())
  const { exitCode, stdout, stderr } = await sh.exec(command)
  const result = { exitCode, stdout, stderr, changes: [] }
  if (exitCode) return result
  for (const path of sh.fs.getAllPaths()) {
    if (!existing.has(path) && !path.startsWith('/work/')) throw Error('Outputs must stay under /work')
  }
  let budget = 256
  async function collect(dir) {
    for (const name of await sh.fs.readdir(dir)) {
      const path = dir + '/' + name
      if (--budget < 0 || path.length > 4096) throw Error('Too many snapshot entries')
      const stat = await sh.fs.lstat(path)
      if (stat.isDirectory) await collect(path)
      else if (!stat.isFile) throw Error('Unexpected file type')
      else {
        const text = await sh.fs.readFile(path, 'utf8')
        if (text !== files[path]) result.changes.push({ path, text })
      }
    }
  }
  await collect('/work')
  for (const path of Object.keys(files)) {
    if (!await sh.fs.exists(path)) result.changes.push({ path, text: null })
  }
  return result
}

self.onmessage = async ({ data }) => {
  try {
    const result = await run(data)
    if (JSON.stringify(result).length > 65536) throw Error('Output limit')
    self.postMessage(result)
  } catch (error) {
    self.postMessage({ error: String(error).slice(0, 500) })
  }
}
