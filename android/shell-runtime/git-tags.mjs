import { Buffer } from 'buffer'
import { isDescendent, listTags, readCommit, resolveRef, writeTag } from 'isomorphic-git'
import { identityForCommit } from './git-commit.mjs'
import { revision } from './git-diff.mjs'

export function tagQuery(args) {
  return !args.length || ['-l', '--list', '--points-at', '--contains'].includes(args[0])
}

export async function tags(repo, args) {
  const [action, param, ...extra] = args
  if (extra.length || param?.startsWith('-')) {
    throw Error('Expected git tag [-l pattern | --points-at commit | --contains commit]')
  }
  const names = (await listTags(repo)).sort()
  if (action === '--contains' || action === '--points-at') {
    const target = (await readCommit({ ...repo, oid: await revision(repo, param ?? 'HEAD') })).oid
    const rows = []
    for (const tag of names) {
      const ref = await resolveRef({ ...repo, ref: 'refs/tags/' + tag })
      const { oid } = await readCommit({ ...repo, oid: ref })
      if (oid === target || action === '--contains' && await isDescendent({ ...repo, oid, ancestor: target })) {
        rows.push(tag)
      }
    }
    return rows
  }
  if (!param) {
    return names
  }
  if (param.length > 128) {
    throw Error('Tag pattern is too long')
  }
  // Match '*' and '?' without interpreting a user-supplied regular expression.
  const matches = name => {
    let row = [true]
    for (const c of param) {
      const next = [c === '*' && row[0]]
      for (let i = 0; i < name.length; i++) {
        next.push(c === '*' ? next[i] || row[i + 1] : (c === '?' || c === name[i]) && row[i])
      }
      row = next
    }
    return row[name.length]
  }
  return names.filter(matches)
}

export async function planTag(repo, current, request, pending, args) {
  let message
  let annotated = false
  let remove = false
  const words = []
  for (let i = 0; i < args.length; i++) {
    const value = args[i]
    if (value === '-m' || value === '--message') {
      if (message !== undefined || !args[i + 1]?.trim()) {
        throw Error('Expected one tag message')
      }
      message = args[++i]
    } else if (value === '-a' || value === '--annotate') {
      annotated = true
    } else if (value === '-d' || value === '--delete') {
      remove = true
    } else if (value.startsWith('-')) {
      throw Error('Unsupported tag option: ' + value)
    } else {
      words.push(value)
    }
  }
  const [name, target = 'HEAD'] = words
  if (!name || !/^[\p{L}\p{N}_][\p{L}\p{N}_./-]{0,127}$/u.test(name) || name.includes('..') ||
      name.split('/').some(p => !p || p.startsWith('.') || p.endsWith('.') || p.endsWith('.lock')) ||
      words.length > 2 || annotated && !message || remove && (words.length !== 1 || message)) {
    throw Error('Expected git tag [-a -m message] name [commit] or git tag -d name')
  }
  const root = repo.dir + '/.git/'
  const ref = 'refs/tags/' + name
  const path = root + ref
  const names = await listTags(repo)
  const loose = await request('gitTag', path)
  if (remove) {
    if (!names.includes(name)) {
      throw Error('Unknown tag: ' + name)
    }
    const old = await resolveRef({ ...repo, ref })
    const packed = root + 'packed-refs'
    const before = await repo.fs.promises.readFile(packed, 'utf8').catch(error => {
      if (error.code !== 'ENOENT') {
        throw error
      }
      return ''
    })
    const lines = before.match(/[^\n]*\n|[^\n]+$/g) ?? []
    const index = lines.findIndex(line => line.trimEnd() === old + ' ' + ref || line.trimEnd().endsWith(' ' + ref))
    if (index !== -1) {
      lines.splice(index, lines[index + 1]?.startsWith('^') ? 2 : 1)
      pending.set(packed, Buffer.from(lines.join('')))
    }
    if (loose) {
      pending.set(path, null)
    }
    if (!pending.size) {
      throw Error('Cannot resolve local tag')
    }
    return 'Deleted tag ' + name + ' (was ' + old.slice(0, 7) + ')\n'
  }
  const n = name.toLowerCase()
  if (loose || names.some(tag => {
    const lower = tag.toLowerCase()
    return lower === n || lower.startsWith(n + '/') || n.startsWith(lower + '/')
  })) {
    throw Error('Tag already exists or conflicts with another tag: ' + name)
  }
  const object = (await readCommit({ ...repo, oid: await revision(repo, target) })).oid
  const oid = message ? await writeTag({ ...current, tag: {
    object, type: 'commit', tag: name, tagger: await identityForCommit(repo), message,
  } }) : object
  pending.set(path, Buffer.from(oid + '\n'))
  return ''
}
