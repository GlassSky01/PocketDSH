import test from 'node:test'
import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import { mkdtempSync, mkdirSync, readFileSync, readdirSync, renameSync, writeFileSync, rmSync } from 'node:fs'
import { join } from 'node:path'
import { tmpdir } from 'node:os'
import { gitCommand } from './git.mjs'
import { fileBroker } from './broker.mjs'

test('batch reads preserve request order, enforce backpressure, and reject partial responses', async () => {
  const events = []
  const { request, reply } = fileBroker(event => events.push(event))
  const work = Array.from({ length: 1024 }, (_, i) => request.gitHash(String(i)))
  for (let round = 0; round < 2; round++) {
    await Promise.resolve()
    assert.equal(events.length, 8)
    for (const { id, op, path } of events.splice(0).reverse()) {
      assert.equal(op, 'gitHashBatch')
      reply({ id, value: JSON.parse(path) })
    }
  }
  assert.deepEqual(await Promise.all(work), work.map((_, i) => String(i)))
  const failed = Promise.all([request('list', 'a'), request('list', 'b')])
  await Promise.resolve()
  reply({ id: events[0].id, value: [[]] })
  await assert.rejects(failed, /batch reply/)
})

test('status and diff use native hashes for a large repository and only transfer modified text', async t => {
  const dir = mkdtempSync(join(tmpdir(), 'pdsh-batch-'))
  t.after(() => rmSync(dir, { recursive: true, force: true }))
  const git = (...args) => execFileSync('git', ['-c', 'core.autocrlf=false', '-c', 'commit.gpgsign=false',
    '-c', 'user.name=Fixture', '-c', 'user.email=test@example.invalid', ...args], { cwd: dir, encoding: 'utf8' })
  git('init', '-q', '-b', 'main')
  for (let i = 0; i < 16; i++) {
    mkdirSync(join(dir, 'folder' + i))
    for (let n = 0; n < 64; n++) {
      writeFileSync(join(dir, 'folder' + i, 'item' + n), 'x'.repeat(5000) + i + '-' + n + '\n')
    }
  }
  writeFileSync(join(dir, 'sample.bin'), Buffer.alloc(5 * 1024 * 1024))
  writeFileSync(join(dir, 'before'), 'rename me\n')
  writeFileSync(join(dir, 'note'), 'old\n')
  git('add', '.')
  git('commit', '-qm', 'initial')
  renameSync(join(dir, 'before'), join(dir, 'after'))
  git('add', '-A')
  writeFileSync(join(dir, 'note'), 'updated\n')
  let operations = 0
  let hashes = 0
  let transferred = []
  const handle = (op, path) => {
    assert.ok(path.startsWith('/work') && !path.includes('..'))
    const p = join(dir, path.slice(5))
    if (op === 'list') {
      return readdirSync(p, { withFileTypes: true }).map(e => e.name + (e.isDirectory() ? '/' : ''))
    }
    const bytes = readFileSync(p)
    if (op === 'gitHash') {
      hashes++
      return createHash('sha1').update('blob ' + bytes.length + '\0').update(bytes).digest('hex')
    }
    assert.equal(op, 'gitRead')
    if (!path.includes('/.git/')) {
      transferred.push(path)
    }
    return bytes.toString('base64')
  }
  const { request, reply } = fileBroker(({ id, op, path }) => {
    operations++
    setImmediate(() => reply({ id, value: op.endsWith('Batch')
      ? JSON.parse(path).map(p => handle(op.slice(0, -5), p)) : handle(op, path) }))
  })
  for (const args of [['status', '--short'], ['diff', '--name-only'], ['diff'], ['status', '--short', '--', 'note']]) {
    operations = 0
    hashes = 0
    transferred = []
    const result = await gitCommand(request, () => false).execute(args, { cwd: '/work' })
    assert.equal(result.exitCode, 0, result.stderr)
    assert.equal(result.stdout, git(...args))
    assert.ok(operations < 150, 'IPC count ' + operations)
    assert.equal(hashes, args.includes('note') ? 1 : 1027)
    assert.deepEqual(transferred, args.length === 1 ? ['/work/note'] : [])
  }
})
