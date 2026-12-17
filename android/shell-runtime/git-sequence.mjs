import { Buffer } from 'buffer'
import { findMergeBase, readCommit, resolveRef, writeCommit } from 'isomorphic-git'
import { revision } from './git-diff.mjs'
import { identityForCommit } from './git-commit.mjs'
import { encodeIndex, readIndex } from './git-index.mjs'
import { bytes, commitFiles, mergeFiles, same, saveTree } from './git-merge.mjs'
import { statusRows } from './git-status.mjs'
import { safeFile } from './git-worktree.mjs'

const id = value => typeof value === 'string' && /^[0-9a-f]{40}$/.test(value)
const short = value => value.slice(0, 7)
const subject = message => message.split(/\r?\n/)[0]
export const sequencing = ['merge', 'rebase', 'revert', 'cherry-pick']
export const sequenceFile = dir => dir + '/.git/PDSH_SEQUENCE'

export async function sequenceState(repo) {
  const raw = await repo.fs.promises.readFile(sequenceFile(repo.dir)).catch(e => {
    if (e.code !== 'ENOENT') throw e
  })
  if (!raw) return null
  if (raw.length > 65536) throw Error('Invalid operation record')
  const state = JSON.parse(raw.toString('utf8'))
  const { kind, ref, original, head, todo, mainline, message, noCommit, trace } = state
  if (state.version !== 1 || !sequencing.includes(kind) || typeof ref !== 'string' || !ref.startsWith('refs/heads/') ||
      !id(original) || !id(head) || !Array.isArray(todo) || !todo.length || todo.length > 32 || !todo.every(id) ||
      !Number.isInteger(mainline) || mainline < 0 || mainline > 99 || typeof message !== 'string' || message.includes('\0') ||
      typeof noCommit !== 'boolean' || typeof trace !== 'boolean' || (kind === 'merge' && todo.length !== 1)) {
    throw Error('Invalid operation record')
  }
  return state
}

async function resolve(repo, ref) {
  if (!ref || ref.startsWith('-')) throw Error('Expected a revision')
  return (await readCommit({ ...repo, oid: await revision(repo, ref) })).oid
}

async function common(repo, a, b) {
  if (a === b) return a
  const bases = await findMergeBase({ ...repo, oids: [a, b] })
  if (bases.length !== 1) throw Error('A unique common ancestor is required')
  return bases[0]
}

async function linear(repo, end, start) {
  const ids = []
  for (let next = end; next !== start;) {
    if (!next || ids.length >= 32) throw Error('Expected a linear range of up to 32 commits')
    const { commit } = await readCommit({ ...repo, oid: next })
    if (commit.parent.length !== 1) throw Error('Merge commits are unsupported in a linear range')
    ids.push(next)
    next = commit.parent[0]
  }
  return ids.reverse()
}

async function begin(repo, ref, original, kind, args) {
  const state = { version: 1, kind, ref, original, head: original, todo: [], mainline: 0, message: '', noCommit: false, trace: false }
  const revisions = []
  let onto
  for (let i = 0; i < args.length; i++) {
    const arg = args[i]
    if (!arg.startsWith('-')) revisions.push(arg)
    else if (arg === '--no-edit' && kind !== 'rebase') continue
    else if (kind === 'merge' && arg === '--no-ff') continue
    else if (kind === 'merge' && (arg === '-m' || arg === '--message')) {
      const message = args[++i]?.trim()
      if (!message) throw Error('Expected a merge message')
      state.message = message
    } else if (kind === 'rebase' && arg === '--onto' && args[i + 1] && !onto) onto = await resolve(repo, args[++i])
    else if (kind === 'cherry-pick' && arg === '-x') state.trace = true
    else if (['revert', 'cherry-pick'].includes(kind) && (arg === '--no-commit' || arg === '-n')) state.noCommit = true
    else if (['revert', 'cherry-pick'].includes(kind) && (arg === '-m' || arg === '--mainline') && /^[1-9]\d?$/.test(args[i + 1])) {
      state.mainline = Number(args[++i])
    } else throw Error('Unsupported ' + kind + ' option: ' + arg)
  }
  if (kind === 'rebase' || kind === 'merge') {
    if (revisions.length !== 1) throw Error('Expected a single revision')
    const target = await resolve(repo, revisions[0])
    const base = await common(repo, original, target)
    if (kind === 'merge') {
      if (base !== target) state.todo = [target]
      state.message ||= "Merge branch '" + revisions[0] + "'"
    } else {
      state.head = onto || target
      state.todo = await linear(repo, original, base)
      if (base === target && !onto) {
        state.todo = []
        state.head = original
      }
    }
  } else {
    for (const spec of revisions) {
      const range = spec.split('..')
      if (range.length === 1) state.todo.push(await resolve(repo, spec))
      else if (range.length === 2) {
        const ids = await linear(repo, await resolve(repo, range[1] || 'HEAD'), await resolve(repo, range[0] || 'HEAD'))
        state.todo.push(...(kind === 'revert' ? ids.reverse() : ids))
      } else throw Error('Expected a commit or A..B range')
    }
    if (!state.todo.length || state.todo.length > 32 || state.noCommit && state.todo.length !== 1) {
      throw Error('Expected 1 to 32 commits, or one with --no-commit')
    }
  }
  return state
}

async function step(repo, state) {
  const source = state.todo[0]
  const { commit } = await readCommit({ ...repo, oid: source })
  const { kind, mainline, head } = state
  if (kind === 'merge') return { base: await common(repo, head, source), other: source, parent: [head, source], message: state.message }
  if (commit.parent.length > 1 && !mainline || mainline > commit.parent.length) {
    throw Error('Specify a valid mainline with -m <parent-number> for a merge commit')
  }
  const parent = commit.parent[(mainline || 1) - 1]
  if (kind === 'revert') {
    return { base: source, other: parent, parent: [head],
      message: 'Revert "' + subject(commit.message) + '"\n\nThis reverts commit ' + source + '.\n' }
  }
  const trace = state.trace ? '\n\n(cherry picked from commit ' + source + ')\n' : ''
  return { base: parent, other: source, parent: [head], author: commit.author,
    message: trace ? commit.message.trimEnd() + trace : commit.message }
}

async function fresh(repo, index, checkHead) {
  if (index.conflicts.size) throw Error('Resolve unmerged files with git add before continuing')
  const rows = await statusRows(repo, [], false)
  for (const { path, values: [, head, work, stage] } of rows) {
    if ((checkHead && head !== stage) || (stage && work !== stage)) {
      throw Error('Local changes would be overwritten: ' + path)
    }
  }
}

async function apply(repo, current, request, pending, index, result) {
  const { files, conflicts = new Map(), markers = new Map() } = result
  const paths = new Set([...index.files.keys(), ...index.conflicts.keys(), ...files.keys(), ...conflicts.keys()])
  const changes = [...paths].filter(p => index.conflicts.has(p) || conflicts.has(p) || !same(index.files.get(p), files.get(p)))
  if (changes.length > 96) throw Error('Operation exceeds 96 changed files')
  for (const path of changes) {
    safeFile(path)
    const file = repo.dir + '/' + path
    const exists = await request('gitCheckout', file)
    if (!index.files.has(path) && !index.conflicts.has(path) && exists) throw Error('Untracked file would be overwritten: ' + path)
    const data = markers.get(path) ?? await bytes(current, files.get(path))
    if (data || exists) pending.set(file, data)
  }
  if (changes.length) pending.set(repo.dir + '/.git/index', await encodeIndex(files, conflicts))
}

export async function takeSide(repo, request, pending, options) {
  const side = options[0] === '--ours' ? 1 : 2
  const paths = options.slice(options[1] === '--' ? 2 : 1)
  if (!paths.length || paths.length > 96) throw Error('Specify the unmerged file paths')
  const index = await readIndex(repo)
  await request('gitRestore', repo.dir + '/.git/index')
  for (const path of paths) {
    const entry = index.conflicts.get(safeFile(path))?.[side]
    if (!entry) throw Error('No such conflict side: ' + path)
    const file = repo.dir + '/' + path
    await request('gitCheckout', file)
    pending.set(file, await bytes(repo, entry))
  }
  return ''
}

export async function planSequence(repo, current, request, pending, ref, kind, args, previous) {
  const meta = repo.dir + '/.git/'
  const record = sequenceFile(repo.dir)
  const tip = await resolveRef({ ...repo, ref })
  const index = await readIndex(repo)
  const action = args.length === 1 && ['--abort', '--continue', '--skip'].includes(args[0]) ? args[0] : null
  if (previous && (previous.kind !== kind || previous.ref !== ref || previous.head !== tip)) {
    throw Error('The branch or operation changed. Check the repository before continuing.')
  }
  if (previous && (!action || kind === 'merge' && action === '--skip')) throw Error('Use git ' + previous.kind + ' --continue or --abort')
  if (!previous && action) throw Error('No ' + kind + ' in progress')
  await request('gitReplay', record)
  const state = previous ?? await begin(repo, ref, tip, kind, args)
  const lines = []
  if (!action && !state.todo.length && state.head === tip) return { stdout: 'Already up to date.\n' }
  if (!action || action === '--continue') await fresh(repo, index, !action)
  if (!previous) {
    await request('gitWatch', meta + 'ORIG_HEAD')
    pending.set(meta + 'ORIG_HEAD', Buffer.from(tip + '\n'))
  }
  if (action === '--abort') {
    state.head = state.original
    state.todo = []
    lines.push('Aborted ' + kind + '.')
  }
  if (action === '--skip') state.todo.shift()
  const identity = state.todo.length && !state.noCommit ? await identityForCommit(repo) : null
  let files = await commitFiles(current, state.head)
  let result = { files }
  let useIndex = action === '--continue'
  let conflict = false
  while (state.todo.length) {
    const next = state.todo[0]
    const info = await step(current, state)
    result = useIndex ? { files: index.files } : await mergeFiles(current,
      await commitFiles(current, info.base), files, await commitFiles(current, info.other), short(next))
    useIndex = false
    if (result.conflicts?.size) {
      conflict = true
      for (const path of result.conflicts.keys()) lines.push('CONFLICT: ' + path)
      lines.push('Resolve and git add the files, then git ' + kind + ' --continue, or git ' + kind + ' --abort.')
      const data = Buffer.from(JSON.stringify(state) + '\n')
      if (data.length > 65536) throw Error('Operation record too large')
      pending.set(record, data)
      break
    }
    files = result.files
    if (!state.noCommit) {
      const tree = await saveTree(current, files)
      const before = (await readCommit({ ...current, oid: state.head })).commit.tree
      if (tree === before && kind !== 'merge') {
        if (kind !== 'rebase') throw Error('Empty ' + kind + (previous ? '. Use --skip or --abort.' : '. No changes applied.'))
        lines.push('Skipped already applied commit ' + short(next))
      } else {
        state.head = await writeCommit({ ...current, commit: { tree, parent: info.parent,
          author: info.author ?? identity, committer: identity, message: info.message.trimEnd() + '\n' } })
        lines.push('[' + short(state.head) + '] ' + subject(info.message))
      }
    }
    state.todo.shift()
  }
  await apply(repo, current, request, pending, index, result)
  if (previous && !conflict) pending.set(record, null)
  if (state.head !== tip) pending.set(meta + ref, Buffer.from(state.head + '\n'))
  if (!conflict && kind === 'rebase' && action !== '--abort') lines.push('Successfully rebased ' + ref + '.')
  return { stdout: lines.map(l => l + '\n').join(''), conflict,
    reflog: kind + (action ? ' ' + action : '') + ': ' + (lines[0] ?? short(state.head)) }
}
