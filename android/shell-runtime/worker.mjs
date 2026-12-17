import { Bash } from 'just-bash/browser'

import { workspace } from './workspace.mjs'

const create = options => new Bash({
  ...options,
  commands: ['echo', 'printf', 'cat', 'cp', 'mv', 'grep', 'sed', 'sort', 'wc', 'head', 'tail', 'ls', 'rm', 'awk', 'tr', 'cut', 'uniq', 'find', 'diff'],
  executionLimits: { maxFileSystemBytes: 2097152, maxLoopIterations: 500, maxCommandCount: 3000,
    maxCallDepth: 20, maxOutputSize: 65536, maxStringLength: 262144, maxArrayElements: 4096,
    maxBraceExpansionResults: 512, maxFileDescriptors: 64, maxHeredocSize: 65536,
    maxSourceBytes: 65536, maxSubstitutionDepth: 16, maxExecDepth: 16 },
})

let sequence = 0
const pending = new Map()
function request(op, path) {
  return new Promise(resolve => {
    const id = ++sequence
    pending.set(id, resolve)
    self.postMessage({ id, op, path })
  })
}

async function run({ command, files, cwd = '/work', env = {} }) {
  const drive = files ? null : workspace(request)
  const sh = create({ cwd, env: { ...env, HOME: '/home/user' }, ...(drive ? { fs: drive.fs } : { files }) })
  const { exitCode, stdout, stderr } = await sh.exec(command)
  const changes = drive && exitCode === 0 ? await drive.changes() : []
  return { exitCode, stdout, stderr, changes }
}

self.onmessage = async ({ data }) => {
  if (data.id) {
    pending.get(data.id)?.(data.value)
    pending.delete(data.id)
    return
  }
  try {
    const result = await run(data)
    if (JSON.stringify(result).length > 65536) throw Error('Output limit')
    self.postMessage(result)
  } catch (error) {
    self.postMessage({ error: String(error).slice(0, 500) })
  }
}
