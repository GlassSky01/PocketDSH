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

test('binary originals, copied guest reads and no-op rewrites stay byte-exact', async () => {
  const values = {
    opaque: { bytes: 'AP+A/g==' },
    malformed: { bytes: 'wK8=' },
    bom: '\uFEFF好',
    empty: '',
    literal: '{"bytes":"AA=="}',
  }
  const drive = workspace(async (op, path) => op === 'list' ? Object.keys(values) : values[path.slice(6)] ?? null)
  for (const [name, value] of Object.entries(values)) {
    const path = '/work/' + name
    const expected = typeof value === 'string' ? Buffer.from(value) : Buffer.from(value.bytes, 'base64')
    const view = await drive.guestBytes(path)
    assert.deepEqual(Buffer.from(view), expected)
    view.fill(255)
    assert.deepEqual(Buffer.from(await drive.fs.readFileBuffer(path)), expected)
    await drive.fs.writeFile(path, Uint8Array.from(expected))
  }
  assert.deepEqual(await drive.changes(), [])
  await drive.fs.mv('/work/opaque', '/work/moved')
  await drive.fs.appendFile('/work/malformed', new Uint8Array([0]))
  const edits = await drive.changes()
  assert.ok(edits.some(edit => edit.path === '/work/opaque' && edit.text === null))
  assert.ok(edits.some(edit => edit.path === '/work/moved' && edit.bytes === values.opaque.bytes))
  assert.ok(edits.some(edit => edit.path === '/work/malformed' && edit.bytes === 'wK8A'))
})

test('script limits count decoded output, including the last byte', async () => {
  const drive = workspace(async op => op === 'list' ? [] : null)
  const data = new Uint8Array(2097152).fill(255)
  await drive.fs.writeFile('/work/first', data)
  await drive.fs.writeFile('/work/second', data)
  const edits = await drive.changes()
  assert.equal(edits.length, 2)
  assert.equal(Buffer.from(edits[0].bytes, 'base64').length, data.length)
  await drive.fs.writeFile('/work/extra', new Uint8Array([0]))
  await assert.rejects(drive.changes(), /4 MiB/)
  const single = workspace(async op => op === 'list' ? [] : null)
  await single.fs.writeFile('/work/too-big', new Uint8Array(2097153))
  await assert.rejects(single.changes(), /2 MiB/)
})

test('invalid input envelopes never turn into empty files', async () => {
  for (const value of [{ bytes: 'X' }, { bytes: 'AB==' }, { text: '' }, false]) {
    const drive = workspace(async op => op === 'list' ? ['bad'] : value)
    await assert.rejects(drive.fs.readFile('/work/bad'), /Invalid binary/)
    await assert.rejects(drive.changes())
  }
})
