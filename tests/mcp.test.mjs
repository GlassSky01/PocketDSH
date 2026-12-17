import assert from 'node:assert/strict'
import { test } from 'node:test'
import { readFileSync } from 'node:fs'
import { registerHooks, stripTypeScriptTypes } from 'node:module'

const vault = new Map()
let stored = '{}'
let failSave = false
const resets = []
globalThis.window = {}
globalThis.localStorage = {
  getItem: () => stored,
  setItem: (_, value) => {
    if (failSave) {throw new Error('No space')}
    stored = value
  },
}
globalThis.bridge = async (method, {id, value}) => {
  if (method === 'mcp.reset') {resets.push(id); return}
  assert.equal(method, 'vault.set')
  if (value == null) {vault.delete(id)} else {vault.set(id, value)}
}
registerHooks({
  resolve(name, context, next) {
    if (name.endsWith('/bridge.js')) {
      return { url: 'data:text/javascript,export const isAndroidApp=true,callAndroid=globalThis.bridge', shortCircuit: true }
    }
    return next(name.startsWith('.') && context.parentURL?.endsWith('.ts') ? name.replace(/\.js$/, '.ts') : name, context)
  },
  load(url, context, next) {
    if (!url.endsWith('.ts')) {return next(url, context)}
    return { format: 'module', source: stripTypeScriptTypes(readFileSync(new URL(url), 'utf8')), shortCircuit: true }
  },
})
const {saveMcpServer, removeMcpServer, getMcpServers} = await import('../src/services/agentSettings.ts')
const local = {name: 'local', workspace: 'demo', transport: 'stdio', command: '/system/bin/tool',
  args: ['data with whitespace', '--', ''], trusted: true}
test('MCP switches never carry a bearer token into a process or to a different host', async () => {
  const initial = {name: 'test', url: 'https://example.invalid/mcp'}
  assert.equal(await saveMcpServer(initial, 'fake-token', 'one'), true)
  assert.equal(stored.includes('fake-token'), false)
  assert.equal(getMcpServers()[0].token, 'fake-token')
  assert.equal(await saveMcpServer({...initial, url: 'https://other.invalid/mcp'}, 'fake-token', 'one'), false)
  failSave = true
  await assert.rejects(saveMcpServer(local, '', 'one'), /No space/)
  failSave = false
  assert.equal(getMcpServers()[0].token, 'fake-token')
  assert.equal(await saveMcpServer(local, 'fake-token', 'one'), true)
  assert.equal(vault.size, 0)
  assert.deepEqual(getMcpServers(), [])
  assert.deepEqual(getMcpServers('other'), [])
  const expected = {...local, id: 'one'}
  delete expected.workspace
  assert.deepEqual(getMcpServers('demo'), [expected])
  assert.equal(stored.includes(initial.url), false)
  assert.deepEqual(resets, ['one'])
  await removeMcpServer('one')
  assert.deepEqual(getMcpServers('demo'), [])
})

test('MCP rejects untrusted or malformed programs and invalid endpoints', async () => {
  for (const change of [{trusted: false}, {command: 'relative'}, {command: '/test\nsh'}, {args: ['x\0']},
    {args: Array(65).fill('')}, {args: ['x'.repeat(16384)]}, {name: '.bad'}, {workspace: ''}]) {
    assert.equal(await saveMcpServer({...local, ...change}, ''), false)
  }
  for (const url of ['http://example.invalid', 'https://user:pass@example.invalid', 'https://appassets.androidplatform.net./']) {
    assert.equal(await saveMcpServer({name:'bad',url}, ''), false)
  }
  assert.deepEqual(getMcpServers('demo'), [])
})
