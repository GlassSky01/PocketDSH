import { javascriptCommands } from './guest-js.mjs'
import { pythonCommands } from './guest-python.mjs'
import { gitCommand } from './git.mjs'
import { Bash } from 'just-bash/browser'

import { workspace } from './workspace.mjs'

// Browser implementations only. No host paths, network or process APIs.
const commands = [
  'echo', 'cat', 'printf', 'ls', 'mkdir', 'rmdir', 'touch', 'rm', 'cp', 'mv', 'pwd', 'readlink',
  'head', 'tail', 'wc', 'stat', 'grep', 'fgrep', 'egrep', 'rg', 'sed', 'awk', 'sort', 'uniq', 'comm',
  'cut', 'paste', 'tr', 'rev', 'nl', 'fold', 'expand', 'unexpand', 'strings', 'split', 'column', 'join',
  'tee', 'find', 'basename', 'dirname', 'tree', 'du', 'env', 'printenv', 'alias', 'unalias', 'history',
  'xargs', 'true', 'false', 'yes', 'bash', 'sh', 'jq', 'base64', 'diff', 'date', 'sleep', 'timeout',
  'time', 'seq', 'expr', 'md5sum', 'sha1sum', 'sha256sum', 'file', 'help', 'which', 'tac', 'hostname',
  'whoami', 'od',
]
const create = options => new Bash({
  ...options,
  commands,
  executionLimits: { maxFileSystemBytes: 12582912, maxLoopIterations: 5000, maxCommandCount: 20000,
    maxCallDepth: 20, maxOutputSize: 2097152, maxStringLength: 2097152, maxArrayElements: 4096,
    maxBraceExpansionResults: 512, maxFileDescriptors: 64, maxHeredocSize: 65536,
    maxSourceBytes: 524288, maxSubstitutionDepth: 16, maxExecDepth: 16 },
})

export async function runScript(request, { command, files, cwd = '/work', env = {} }, assets = name => request('runtime', name)) {
  const drive = files ? null : workspace(request)
  const git = {}
  let state
  const name = 'pdsh_state_' + crypto.randomUUID().replaceAll('-', '')
  const capture = { name, execute: async (_, ctx) => {
    const exported = Object.entries(ctx.exportedEnv ?? {}).filter(([key, value]) =>
      !['PWD', 'OLDPWD', 'HOME'].includes(key) &&
      (key !== 'PATH' || key in env || value !== '/usr/bin:/bin'))
    state = { cwd: ctx.cwd, env: Object.fromEntries(exported) }
    return { stdout: '', stderr: '', exitCode: 0 }
  } }
  const sh = create({ cwd, env: { ...env, HOME: '/home/user' }, customCommands: drive ? [capture,
    gitCommand(request, drive.dirty, drive, git), ...pythonCommands(drive, assets), ...javascriptCommands(drive)] : [capture],
    ...(drive ? { fs: drive.fs } : { files }) })
  const { exitCode, stdout, stderr } = await sh.exec(drive
    ? command + '\ncase $? in 0) ' + name + ';; *) exit "$?";; esac' : command)
  const changes = drive && exitCode === 0 ? await drive.changes() : []
  if (git.entries && changes.length) throw Error('Run Git writes separately from script edits')
  return { exitCode, stdout, stderr, changes, state, gitConflict: !!git.conflict, git: exitCode === 0 || git.conflict ? git.entries : undefined }
}
