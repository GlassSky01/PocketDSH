import test from 'node:test'
import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { existsSync, mkdtempSync, readFileSync, readdirSync, writeFileSync, mkdirSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { workspace } from './workspace.mjs'
import { gitCommand } from './git.mjs'

test('local Git matches native queries and produces a valid index and commit', async t => {
  const dir = mkdtempSync(join(tmpdir(), 'pdsh-git-'))
  t.after(() => rmSync(dir, { recursive: true, force: true }))
  const git = (...args) => execFileSync('git', ['-c', 'core.autocrlf=false', '-c', 'commit.gpgsign=false',
    '-c', 'user.name=Fixture', '-c', 'user.email=test@example.invalid', ...args], { cwd: dir, encoding: 'utf8' })
  git('init', '-q', '-b', 'main')
  mkdirSync(join(dir, 'nested'))
  const write = (name, text) => writeFileSync(join(dir, name), text)
  write('tracked.txt', 'first\n')
  write('nested/a.bin', Buffer.from([0, 255, 1]))
  git('add', '.')
  git('commit', '-qm', 'initial')
  write('tracked.txt', 'second')
  write('removed.txt', 'deleted later\n')
  git('add', '.')
  git('commit', '-qm', 'second')
  rmSync(join(dir, 'removed.txt'))
  write('added.txt', 'added\n')
  write('tracked.txt', 'staged\n')
  git('add', '-A')
  write('tracked.txt', 'unstaged\n')
  write('other.txt', 'new')
  write('nested/a.bin', Buffer.from([0, 254, 2]))
  const request = async (op, key) => {
    assert.ok(key.startsWith('/work') && !key.includes('..'))
    const file = join(dir, key.slice(5))
    if (op === 'list') return readdirSync(file, { withFileTypes: true }).map(f => f.name + (f.isDirectory() ? '/' : ''))
    if (op === 'gitWatch' || op === 'gitStage') return true
    if (op === 'read') return readFileSync(file, 'utf8')
    assert.equal(op, 'gitRead')
    return readFileSync(file).toString('base64')
  }
  const run = args => gitCommand(request, () => false).execute(args, { cwd: '/work/nested' })
  for (const packed of [false, true]) {
    if (packed) git('gc', '--quiet')
    for (const cmd of ['branch --show-current', 'log --oneline -n 1', 'rev-parse HEAD', 'ls-files', 'status --short',
      'diff', 'diff --cached', 'diff HEAD', 'diff --staged --name-status', 'diff --name-only',
      'diff -- tracked.txt', 'diff HEAD~1 HEAD', 'show HEAD:tracked.txt', 'show HEAD~1:tracked.txt',
      'show :tracked.txt', 'show --oneline HEAD', 'show --oneline HEAD^', 'show --oneline -s HEAD']) {
      const args = cmd.split(' ')
      const result = await run(args)
      assert.equal(result.exitCode, 0, cmd + result.stderr)
      assert.equal(result.stdout, git(...args), cmd)
    }
  }
  for (const args of [
    ['show', 'HEAD:../outside'], ['show', 'HEAD:nested/a.bin'], ['show', 'HEAD:missing'], ['show', ':removed.txt'],
    ['diff', '--output=write.patch'], ['diff', '--', '../outside'], ['diff', 'HEAD~9', 'HEAD'],
  ]) {
    const failure = await run(args)
    assert.notEqual(failure.exitCode, 0, args.join(' '))
    assert.equal(failure.stdout, '')
  }
  assert.notEqual((await run(['commit'])).exitCode, 0)
  assert.notEqual((await run(['push'])).exitCode, 0)
  const mutate = async args => {
    const drive = workspace(request)
    const plan = {}
    const result = await gitCommand(request, drive.dirty, drive, plan).execute(args, { cwd: '/work' })
    assert.equal(result.exitCode, 0, args.join(' ') + ': ' + result.stderr)
    for (const entry of plan.entries ?? []) {
      const path = join(dir, entry.path.slice(5))
      mkdirSync(join(path, '..'), { recursive: true })
      writeFileSync(path, Buffer.from(entry.bytes, 'base64'))
    }
    for (const edit of await drive.changes()) writeFileSync(join(dir, edit.path.slice(5)), edit.text)
    return result.stdout
  }
  git('config', 'user.name', 'Fixture')
  git('config', 'user.email', 'test@example.invalid')
  await mutate(['restore', 'tracked.txt'])
  assert.equal(readFileSync(join(dir, 'tracked.txt'), 'utf8'), 'staged\n')
  await mutate(['restore', '--staged', 'tracked.txt'])
  assert.equal(git('show', ':tracked.txt'), 'second')
  await mutate(['add', '--', 'tracked.txt', 'other.txt'])
  assert.equal(git('show', ':tracked.txt'), 'staged\n')
  assert.equal(git('show', ':other.txt'), 'new')
  const old = git('rev-parse', 'HEAD')
  await mutate(['commit', '-m', 'device commit'])
  assert.equal(git('rev-parse', 'HEAD^'), old)
  assert.equal(git('log', '-1', '--format=%s'), 'device commit\n')
  assert.equal(git('diff', '--cached'), '')
  git('fsck', '--no-dangling')
  await assert.rejects(mutate(['commit', '-m', 'empty']))
  rmSync(join(dir, 'tracked.txt'))
  await mutate(['add', '--', 'tracked.txt'])
  assert.equal(git('diff', '--cached', '--name-status'), 'D\ttracked.txt\n')
  await mutate(['restore', '--staged', '--', 'tracked.txt'])
  assert.equal(git('show', ':tracked.txt'), 'staged\n')
  write('.gitignore', 'ignored.txt\n')
  write('ignored.txt', 'ignored\n')
  await assert.rejects(mutate(['add', 'ignored.txt']))
  assert.equal(git('diff', '--cached'), '')
  await assert.rejects(mutate(['add', '../outside']))
  await assert.rejects(mutate(['restore', '.git/HEAD']))

})

test('linked worktrees, pending edits and missing grants cannot fall through to another repository', async () => {
  const calls = []
  const request = async (op, path) => {
    calls.push([op, path])
    return ['.git']
  }
  const query = dirty => gitCommand(request, () => dirty).execute(['status'], { cwd: '/work/sub' })
  assert.match((await query(true)).stderr, /separate command/)
  assert.equal((await gitCommand(request, () => false).execute(['status'], { cwd: '/tmp' })).exitCode, 1)
  assert.deepEqual(calls, [])
  assert.match((await query(false)).stderr, /Linked/)
  assert.deepEqual(calls, [['list', '/work/sub']])
})

test('empty workspace to first local commit, scoped add, ignored files and deletions', async t => {
  const dir = mkdtempSync(join(tmpdir(), 'pdsh-init-'))
  t.after(() => rmSync(dir, { recursive: true, force: true }))
  const git = (...args) => execFileSync('git', args, { cwd: dir, encoding: 'utf8' })
  const local = key => join(dir, key.slice(5))
  const request = async (op, key) => {
    assert.ok(key.startsWith('/work') && !key.includes('..'))
    const file = local(key)
    if (op === 'gitBranch' || op === 'gitMerge' || op === 'gitCheckout') return existsSync(file)
    if (op === 'list') return readdirSync(file, { withFileTypes: true }).map(f => f.name + (f.isDirectory() ? '/' : ''))
    if (op === 'gitWatch' || op === 'gitStage' || op === 'directory') return true
    try { return readFileSync(file, op === 'gitRead' ? 'base64' : 'utf8') }
    catch (e) { if (op === 'read' && e.code === 'ENOENT') return null; throw e }
  }
  async function run(args, cwd = '/work') {
    const drive = workspace(request)
    const plan = {}
    const result = await gitCommand(request, drive.dirty, drive, plan).execute(args, { cwd })
    assert.equal(result.exitCode, 0, result.stderr)
    const edits = await drive.changes()
    for (const edit of edits) if (edit.directory) mkdirSync(local(edit.path), { recursive: true })
    for (const edit of edits) if (!edit.directory) writeFileSync(local(edit.path), edit.text)
    for (const entry of plan.entries ?? []) {
      const path = local(entry.path)
      if (entry.bytes === null) { rmSync(path); continue }
      mkdirSync(join(path, '..'), { recursive: true })
      writeFileSync(path, Buffer.from(entry.bytes, 'base64'))
    }
    return result.stdout
  }
  await assert.rejects(run(['init', '-b', '../bad']))
  await run(['init', '-b', 'topic'])
  await assert.rejects(run(['init']))
  assert.equal(git('symbolic-ref', '--short', 'HEAD'), 'topic\n')
  git('config', '--local', 'core.autocrlf', 'false')
  git('config', '--local', 'core.editor', 'example')
  await run(['config', '--local', 'user.name', 'Mobile Tester'])
  assert.equal(git('config', '--local', 'core.editor'), 'example\n')
  await run(['config', 'user.email', 'tester@example.invalid'])
  assert.equal(await run(['config', '--get', 'user.name']), 'Mobile Tester\n')
  assert.equal(git('config', '--local', 'user.email'), 'tester@example.invalid\n')
  await assert.rejects(run(['config', '--global', 'user.name', 'Other']))
  await assert.rejects(run(['config', 'user.name', 'Bad\n[core]']))
  mkdirSync(join(dir, 'sub'))
  writeFileSync(join(dir, '.gitignore'), '*.tmp\n')
  writeFileSync(join(dir, 'sub/a.txt'), 'first\n')
  writeFileSync(join(dir, 'sub/ignore.tmp'), 'ignored')
  writeFileSync(join(dir, 'b.txt'), 'root\n')
  await run(['add', '.'], '/work/sub')
  assert.equal(git('ls-files'), 'sub/a.txt\n')
  await run(['add', '.'])
  assert.equal(git('ls-files'), '.gitignore\nb.txt\nsub/a.txt\n')
  await run(['commit', '-m', 'first local commit'])
  assert.equal(git('log', '-1', '--format=%an <%ae>'), 'Mobile Tester <tester@example.invalid>\n')
  assert.equal(git('status', '--porcelain'), '')
  await run(['branch', 'backup'])
  await run(['switch', '-c', 'feature/ui'])
  assert.equal(git('branch', '--show-current'), 'feature/ui\n')
  writeFileSync(join(dir, 'b.txt'), 'feature\n')
  writeFileSync(join(dir, 'new.txt'), 'new\n')
  await run(['add', '.'])
  await run(['commit', '-m', 'feature'])
  writeFileSync(join(dir, 'b.txt'), 'unsaved')
  await assert.rejects(run(['switch', 'topic']), /overwritten/)
  git('add', 'b.txt')
  await assert.rejects(run(['switch', 'topic']), /Staged/)
  git('restore', '--staged', 'b.txt')
  git('restore', 'b.txt')
  writeFileSync(join(dir, 'sub/a.txt'), 'local staged\n')
  git('add', 'sub/a.txt')
  writeFileSync(join(dir, 'sub/a.txt'), 'local unstaged\n')
  await run(['checkout', 'topic'])
  assert.equal(git('show', ':sub/a.txt'), 'local staged\n')
  assert.equal(readFileSync(join(dir, 'sub/a.txt'), 'utf8'), 'local unstaged\n')
  git('restore', '--staged', 'sub/a.txt')
  git('restore', 'sub/a.txt')
  assert.equal(readFileSync(join(dir, 'b.txt'), 'utf8'), 'root\n')
  assert.equal(existsSync(join(dir, 'new.txt')), false)
  assert.equal(git('status', '--porcelain'), '')
  await assert.rejects(run(['branch', '-d', 'feature/ui']), /not merged/)
  await assert.rejects(run(['branch', '-d', 'topic']), /current branch/)
  await run(['branch', '-d', 'backup'])
  writeFileSync(join(dir, 'new.txt'), 'untracked\n')
  await assert.rejects(run(['switch', 'feature/ui']), /overwritten/)
  rmSync(join(dir, 'new.txt'))
  await run(['switch', 'feature/ui'])
  assert.equal(git('status', '--porcelain'), '')
  await run(['switch', 'topic'])
  rmSync(join(dir, 'sub/a.txt'))
  writeFileSync(join(dir, 'b.txt'), 'updated\n')
  await run(['add', '.'])
  assert.equal(git('diff', '--cached', '--name-status'), 'M\tb.txt\nD\tsub/a.txt\n')
  await run(['commit', '-m', 'diverged'])
  const oldHead = git('rev-parse', 'HEAD')
  await assert.rejects(run(['merge', 'feature/ui']), /diverged/)
  assert.equal(git('rev-parse', 'HEAD'), oldHead)
  await run(['switch', '-c', 'ahead'])
  writeFileSync(join(dir, 'b.txt'), 'fast-forward\n')
  await run(['add', 'b.txt'])
  await run(['commit', '-m', 'ahead'])
  await run(['switch', 'topic'])
  writeFileSync(join(dir, 'b.txt'), 'local\n')
  await assert.rejects(run(['merge', '--ff-only', 'ahead']), /overwritten/)
  git('restore', 'b.txt')
  assert.match(await run(['merge', '--ff-only', 'ahead']), /Fast-forward/)
  assert.equal(git('branch', '--show-current'), 'topic\n')
  assert.equal(git('rev-parse', 'HEAD'), git('rev-parse', 'ahead'))
  assert.equal(git('status', '--porcelain'), '')
  assert.match(await run(['merge', 'ahead']), /Already up to date/)
  const index = readFileSync(join(dir, '.git/index'))
  mkdirSync(join(dir, 'inner/.git'), { recursive: true })
  writeFileSync(join(dir, 'inner/another.txt'), 'nested repository')
  await assert.rejects(run(['add', '.']), /Nested repository/)
  assert.deepEqual(readFileSync(join(dir, '.git/index')), index)
  git('fsck', '--no-dangling')
})
