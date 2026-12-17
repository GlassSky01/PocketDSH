import test from 'node:test'
import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { mkdtempSync, readFileSync, readdirSync, writeFileSync, mkdirSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { gitCommand } from './git.mjs'

test('read-only Git matches a local repository before and after packing', async t => {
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
  write('tracked.txt', 'staged\n')
  git('add', 'tracked.txt')
  write('tracked.txt', 'unstaged\n')
  write('other.txt', 'new')
  const request = async (op, key) => {
    assert.ok(key.startsWith('/work') && !key.includes('..'))
    const file = join(dir, key.slice(5))
    if (op === 'list') return readdirSync(file, { withFileTypes: true }).map(f => f.name + (f.isDirectory() ? '/' : ''))
    assert.equal(op, 'gitRead')
    return readFileSync(file).toString('base64')
  }
  const run = args => gitCommand(request, () => false).execute(args, { cwd: '/work/nested' })
  for (const packed of [false, true]) {
    if (packed) git('gc', '--quiet')
    for (const cmd of ['branch --show-current', 'log --oneline -n 1', 'rev-parse HEAD', 'ls-files', 'status --short']) {
      const args = cmd.split(' ')
      const result = await run(args)
      assert.equal(result.exitCode, 0, cmd + result.stderr)
      assert.equal(result.stdout, git(...args), cmd)
    }
  }
  assert.notEqual((await run(['commit'])).exitCode, 0)
  assert.notEqual((await run(['push'])).exitCode, 0)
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
