import { commit, getConfig, readCommit, resolveRef } from 'isomorphic-git'

const emptyTree = '4b825dc642cb6eb9a060e54bf8d69288fbee4904'
const switches = new Set(['--amend', '--no-edit', '--only', '-o', '--reset-author', '--allow-empty'])

// The worker can't open an editor. Require an explicit message or --no-edit.
export function commitOptions(args) {
  const paragraphs = []
  const flags = new Set()
  for (let i = 0; i < args.length; i++) {
    const arg = args[i]
    if (switches.has(arg)) {
      flags.add(arg)
    } else if (arg === '-m' || arg === '--message') {
      if (++i === args.length) {
        throw Error('Missing commit message')
      }
      paragraphs.push(args[i])
    } else if (arg.startsWith('-m')) {
      paragraphs.push(arg.slice(2))
    } else if (arg.startsWith('--message=')) {
      paragraphs.push(arg.slice(10))
    } else {
      throw Error('Unsupported commit option or path: ' + arg)
    }
  }
  const amend = flags.has('--amend')
  const only = flags.has('--only') || flags.has('-o')
  const resetAuthor = flags.has('--reset-author')
  if (!amend && (only || resetAuthor)) {
    throw Error('Use --only or --reset-author with --amend')
  }
  if (!paragraphs.length && !(amend && flags.has('--no-edit'))) {
    throw Error('Use git commit -m "message" or git commit --amend --no-edit')
  }
  const message = paragraphs.join('\n\n')
    .replace(/[ \t\r]+$/gm, '').replace(/\n{3,}/g, '\n\n').replace(/^\n+|\n+$/g, '')
  if (paragraphs.length && !message.trim()) {
    throw Error('Empty commit message')
  }
  return { amend, only, resetAuthor, allowEmpty: flags.has('--allow-empty'), message }
}

export async function identityForCommit(repo) {
  const name = await getConfig({ ...repo, path: 'user.name' })
  const email = await getConfig({ ...repo, path: 'user.email' })
  if (!name || !email || /[<>\p{Cc}]/u.test(name + email)) {
    throw Error('Set user.name and user.email in the local repository config first')
  }
  const now = new Date()
  return { name, email, timestamp: Math.floor(now.getTime() / 1000), timezoneOffset: now.getTimezoneOffset() }
}

export async function planCommit(repo, ref, options) {
  const { amend, only, resetAuthor, allowEmpty } = options
  let previous
  if (amend) {
    const oid = await resolveRef({ ...repo, ref }).catch(e => {
      if (e.code === 'NotFoundError') {
        throw Error('No commit to amend')
      }
      throw e
    })
    previous = (await readCommit({ ...repo, oid })).commit
  }
  const committer = await identityForCommit(repo)
  const message = options.message || previous?.message
  if (!message?.trim()) {
    throw Error('Empty commit message')
  }
  const oid = await commit({
    ...repo, ref, amend, message, committer, noUpdateBranch: true, disallowEmpty: !allowEmpty,
    author: amend && !resetAuthor ? previous.author : committer,
    tree: only ? previous.tree : undefined,
  })
  // isomorphic-git skips disallowEmpty for amendments. Compare with the
  // original parent so a message-only amendment can keep the same tree.
  if (amend && !allowEmpty && previous.parent.length < 2) {
    const parent = previous.parent[0]
    const base = parent ? (await readCommit({ ...repo, oid: parent })).commit.tree : emptyTree
    const { commit: candidate } = await readCommit({ ...repo, oid })
    if (candidate.tree === base) {
      throw Error('Amend would make the commit empty. Use --allow-empty to keep it.')
    }
  }
  return { oid, amend, subject: message.split('\n')[0] }
}
