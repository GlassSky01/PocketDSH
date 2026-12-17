import assert from 'node:assert/strict'
import test from 'node:test'
import { workspace } from './workspace.mjs'

function fixture() {
  const reads = []
  const drive = workspace(async (op, path) => {
    if (op === 'list') return path === '/work' ? ['one.md', 'other.bin', 'sub/'] : ['two.md']
    reads.push(path)
    if (path === '/work/other.bin') throw Error('binary')
    return ['/work/one.md', '/work/sub/two.md'].includes(path) ? 'original' : null
  })
  return { ...drive, reads }
}

test('listing directories does not load sibling contents', async () => {
  const { fs, reads } = fixture()
  assert.deepEqual((await fs.readdir('/work')).sort(), ['one.md', 'other.bin', 'sub'])
  assert.deepEqual(reads, [])
  assert.equal(await fs.readFile('/work/sub/two.md'), 'original')
  assert.equal((await fs.stat('/work/sub/two.md')).size, 8)
  assert.deepEqual(reads, ['/work/sub/two.md'])
})

test('moves preserve data and expose both changes', async () => {
  const { fs, changes } = fixture()
  await fs.mv('/work/one.md', '/work/sub/moved.txt')
  assert.deepEqual(await changes(), [
    { path: '/work/one.md', text: null },
    { path: '/work/sub/moved.txt', text: 'original' },
  ])
})

test('failed out-of-scope write prevents partial writeback', async () => {
  const { fs, changes } = fixture()
  await fs.writeFile('/work/report.txt', 'summary')
  await assert.rejects(fs.writeFile('/tmp/out', 'bad'))
  await assert.rejects(changes())
})

test('append, overwrite and restore produce no net changes', async () => {
  const { fs, changes } = fixture()
  await fs.appendFile('/work/one.md', '!')
  assert.equal(await fs.readFile('/work/one.md'), 'original!')
  await fs.writeFile('/work/one.md', 'original')
  assert.deepEqual(await changes(), [])
})

test('nested creation, move and recursive removal include all text entries', async () => {
  const { fs, changes } = fixture()
  await fs.mkdir('/work/new/inner', { recursive: true })
  await fs.writeFile('/work/new/inner/file.txt', 'x')
  await fs.mv('/work/sub', '/work/new/moved')
  assert.equal(await fs.readFile('/work/new/moved/two.md'), 'original')
  const edits = await changes()
  assert.ok(edits.some(e => e.path === '/work/sub' && !e.directory))
  assert.ok(edits.some(e => e.path === '/work/new/moved' && e.directory))
  assert.ok(edits.some(e => e.path === '/work/new/moved/two.md' && e.text === 'original'))
  await fs.rm('/work/new', { recursive: true })
  assert.deepEqual(await changes(), [
    { path: '/work/sub', directory: false },
    { path: '/work/sub/two.md', text: null },
  ])
})

test('directory operations protect roots and reject cross-grant moves', async () => {
  await assert.rejects(fixture().fs.rm('/work', { recursive: true }))
  await assert.rejects(fixture().fs.mv('/work/sub', '/home/user/.dsh/sub'))
})
