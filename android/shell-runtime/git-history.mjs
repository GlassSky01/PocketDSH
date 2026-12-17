import { currentBranch, listBranches, listTags, readCommit, readTree, TREE, walk } from 'isomorphic-git'
import { checkPath, revision, inspectGit } from './git-diff.mjs'
import { detectRenames, renameFlag } from './git-renames.mjs'

const token = /%(?:[ac][netid]|[hHsbBPpn%D])/g
function parse(args) {
  const flags = { skip: 0, limit: 10, format: 'oneline', paths: [], threshold: 50 }
  for (let i = 0; i < args.length; i++) {
    const arg = args[i]
    if (arg === '--') {
      flags.paths = args.slice(i + 1).map(checkPath)
      if (flags.paths.length > 32) {
        throw Error('Limit the query to 32 paths')
      }
      break
    }
    if (arg === '--oneline') {
      flags.format = 'oneline'
    } else if (arg === '--follow') {
      flags.follow = flags['first-parent'] = true
    } else if (renameFlag(arg) !== undefined) {
      flags.threshold = renameFlag(arg)
      flags.rename = arg
    } else if (['--name-only', '--name-status', '--patch', '-p'].includes(arg)) {
      flags.details = arg
    } else if (/^--(?:since|until|after|before)=/.test(arg)) {
      const [key, value] = arg.slice(2).split('=')
      const time = /^@?\d{9,11}$/.test(value) ? Number(value.replace(/^@/, '')) : Date.parse(value) / 1000
      if (!Number.isFinite(time)) throw Error('Use an ISO date or Unix timestamp')
      flags[key === 'since' || key === 'after' ? 'since' : 'until'] = time
    } else if (arg === '--no-decorate') {
      flags.decorate = false
    } else if (['--all', '--reverse', '--first-parent', '--decorate', '--no-merges', '--merges'].includes(arg)) {
      flags[arg.slice(2)] = true
    } else if (arg === '-n' || /^-(?:n)?\d+$/.test(arg) || arg.startsWith('--max-count=')) {
      const n = arg === '-n' ? args[++i] : arg.replace(/^--max-count=|^-n?/, '')
      if (!/^[1-9]\d?$/.test(n)) {
        throw Error('Expected git log -n 1..99')
      }
      flags.limit = Number(n)
    } else if (/^--skip=\d{1,3}$/.test(arg)) {
      flags.skip = Number(arg.slice(7))
    } else if (/^--(?:author|grep)=.+/.test(arg)) {
      flags[arg.slice(2, arg.indexOf('='))] = arg.slice(arg.indexOf('=') + 1)
    } else if (arg.startsWith('--format=') || arg.startsWith('--pretty=')) {
      const format = arg.slice(9).replace(/^(?:t?format):/, '')
      if (!format || format.length > 512 || format.replace(token, '').includes('%')) {
        throw Error('Unsupported git log format')
      }
      flags.format = format
    } else if (arg && !arg.startsWith('-') && !flags.ref) {
      flags.ref = arg
    } else {
      throw Error('Unsupported git log option: ' + arg)
    }
  }
  if (flags.follow && (flags.paths.length !== 1 || flags.all || !flags.threshold)) {
    throw Error('Use --follow with one file and one history')
  }
  if (flags.all && flags.ref) {
    throw Error('Choose --all or one revision range')
  }
  return flags
}

const short = oid => oid.slice(0, 7)

function date(who) {
  const minutes = who.timezoneOffset
  const clock = new Date((who.timestamp - minutes * 60) * 1000).toISOString().slice(0, 19).replace('T', ' ')
  const zone = Math.floor(Math.abs(minutes) / 60) * 100 + Math.abs(minutes) % 60
  return clock + (minutes > 0 ? ' -' : ' +') + String(zone).padStart(4, '0')
}

function render({ oid, commit }, flags, labels) {
  const { message, parent } = commit
  const [subject, ...body] = message.trim().split(/\n\n/)
  const names = labels.join(', ')
  const title = subject.replace(/\n/g, ' ')
  if (flags.format === 'oneline') {
    return short(oid) + (flags.decorate && names ? ' (' + names + ')' : '') + ' ' + title
  }
  const tokens = { '%': '%', H: oid, h: short(oid), B: message, b: body.length ? body.join('\n\n') + '\n' : '',
    s: title, P: parent.join(' '), p: parent.map(short).join(' '), D: names, n: '\n' }
  for (const [key, who] of [['a', commit.author], ['c', commit.committer]]) {
    tokens[key + 'n'] = who.name
    tokens[key + 'e'] = who.email
    tokens[key + 't'] = who.timestamp
    tokens[key + 'i'] = date(who)
    tokens[key + 'd'] = new Date(who.timestamp * 1000).toUTCString()
  }
  return flags.format.replace(token, tag => tokens[tag.slice(1)])
}

export async function history(repo, args) {
  const flags = parse(args)
  const commits = new Map()
  const seen = new Set()
  const pending = []
  const labels = new Map()
  function load(oid) {
    if (!commits.has(oid)) {
      if (commits.size >= 1536) {
        throw Error('History scan limit exceeded. Choose a narrower range.')
      }
      commits.set(oid, readCommit({ ...repo, oid }))
    }
    return commits.get(oid)
  }
  async function enqueue(oid) {
    const row = await load(oid)
    if (!seen.has(row.oid)) {
      seen.add(row.oid)
      pending.push(row)
    }
  }
  if (flags.all || flags.decorate || flags.format.includes('%D')) {
    const branch = await currentBranch(repo)
    const branches = await listBranches(repo)
    const refs = [...branches.map(name => ['refs/heads/' + name, name === branch ? 'HEAD -> ' + name : name]),
      ...(await listTags(repo)).map(name => ['refs/tags/' + name, 'tag: ' + name])]
    for (const [ref, label] of refs) {
      const { oid } = await load(await revision(repo, ref))
      if (!labels.has(oid)) {
        labels.set(oid, [])
      }
      labels.get(oid).push(label)
      if (flags.all) {
        await enqueue(oid)
      }
    }
  } else if (!flags.ref) {
    flags.ref = 'HEAD'
  }
  if (!flags.all) {
    const range = (flags.ref || 'HEAD').split('..')
    if (range.length > 2 || range[1]?.startsWith('.')) {
      throw Error('Expected one revision or A..B')
    }
    if (range.length === 2) {
      const excluded = [await revision(repo, range[0] || 'HEAD')]
      while (excluded.length) {
        const { oid, commit } = await load(excluded.pop())
        if (!seen.has(oid)) {
          seen.add(oid)
          excluded.push(...commit.parent)
        }
      }
    }
    await enqueue(await revision(repo, range.at(-1) || 'HEAD'))
  }

  const trees = new Map()
  async function lookup(tree, path) {
    for (const part of path.split('/')) {
      if (!tree) {
        return undefined
      }
      if (!trees.has(tree)) {
        const entries = (await readTree({ ...repo, oid: tree })).tree
        trees.set(tree, new Map(entries.map(entry => [entry.path, entry])))
      }
      const entry = trees.get(tree).get(part)
      tree = entry?.oid
    }
    return tree
  }
  async function follow(commit) {
    if (!flags.follow || !commit.parent.length) return
    const path = flags.paths[0]
    const before = (await load(commit.parent[0])).commit.tree
    const oid = await lookup(commit.tree, path)
    if (!oid || await lookup(before, path)) return
    const removed = await walk({ ...repo, trees: [TREE({ ref: before }), TREE({ ref: commit.tree })],
      map: async (name, [a, b]) => {
        if (name === '.') return
        if (!a || await a.oid() === await b?.oid()) return null
        if (!b && await a.type() === 'blob') return { path: name, oid: await a.oid() }
      },
    })
    const pairs = await detectRenames(repo, removed, [{ path, oid }], flags.threshold)
    return pairs.get(path)?.old.path
  }
  async function include(commit) {
    if (commit.committer.timestamp < (flags.since ?? -Infinity) || commit.committer.timestamp > (flags.until ?? Infinity) ||
        flags['no-merges'] && commit.parent.length > 1 || flags.merges && commit.parent.length < 2 ||
        flags.author && !(commit.author.name + ' <' + commit.author.email + '>').includes(flags.author) ||
        flags.grep && !commit.message.includes(flags.grep)) {
      return false
    }
    if (!flags.paths.length) {
      return true
    }
    const before = commit.parent.length ? (await load(commit.parent[0])).commit.tree : undefined
    for (const path of flags.paths) {
      if (await lookup(commit.tree, path) !== await lookup(before, path)) {
        return true
      }
    }
    return false
  }
  const rows = []
  while (pending.length && rows.length < flags.limit) {
    pending.sort((a, b) => b.commit.committer.timestamp - a.commit.committer.timestamp)
    const row = pending.shift()
    const renamed = await follow(row.commit)
    if (await include(row.commit)) {
      if (flags.skip > 0) {
        flags.skip--
      } else {
        let title = render(row, flags, labels.get(row.oid) ?? [])
        if (flags.details) {
          const opts = ['--oneline', row.oid]
          if (flags.details.startsWith('--name-')) opts.push(flags.details)
          if (flags.rename) opts.push(flags.rename)
          if (flags.paths.length) opts.push('--', ...flags.paths)
          if (renamed) opts.push(renamed)
          const details = (await inspectGit(repo, 'show', opts)).split('\n').slice(1).join('\n').trimEnd()
          if (details) title += '\n' + details
        }
        rows.push(title)
      }
    }
    if (renamed) flags.paths[0] = renamed
    if (rows.length < flags.limit) {
      for (const parent of flags['first-parent'] ? row.commit.parent.slice(0, 1) : row.commit.parent) {
        if (!seen.has(parent)) {
          await enqueue(parent)
        }
      }
    }
  }
  return flags.reverse ? rows.reverse() : rows
}
