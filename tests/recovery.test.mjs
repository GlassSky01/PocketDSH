import assert from 'node:assert/strict'
import { test } from 'node:test'
import { readFileSync } from 'node:fs'
import { registerHooks, stripTypeScriptTypes } from 'node:module'

// Exercise real stream adapters with a byte-split native log and in-memory session store.
const stubs = {
  '../android/bridge.js': 'export const callAndroid = (...args) => globalThis.bridge(...args)',
  './db.js': 'export const loadSession = async () => globalThis.session, saveSession = async value => {globalThis.session = value}, reportStorageError = () => error => {throw error}',
  '../../i18n/index.js': 'export const translate = () => ""',
  '../android/network.js': 'export const fetchWithAndroid = () => {}',
  '../../utils/resizeUploadImage.js': 'export const resizeUploadImage = () => {}',
  '../modelSettings.js': 'export const anthropicEndpoint=0,defaultBaseURL=0,openAIEndpoint=0,supportsDeepSeekChatExtras=0',
}
globalThis.__API_ORIGIN__ = ''
registerHooks({
  resolve(name, context, next) {
    if (stubs[name]) {return { url: 'data:text/javascript,' + encodeURIComponent(stubs[name]), shortCircuit: true }}
    return next(name.startsWith('.') ? name.replace(/\.js$/, '.ts') : name, context)
  },
  load(url, context, next) {
    if (!url.endsWith('.ts')) {return next(url, context)}
    return { format: 'module', source: stripTypeScriptTypes(readFileSync(new URL(url), 'utf8'), { mode: 'transform' }),
      shortCircuit: true }
  },
})
const { recoverSessions } = await import('../src/services/chat/recovery.ts')
const { nextRound } = await import('../src/services/chat/goals.ts')
const tool = { type: 'pocketdsh_tool', id: '1:write', name: 'write', input: '{"file_path":"测试"}', status: 'wip' }
const result = { type: 'pocketdsh_result', result: {
  id: 'write', activityId: tool.id, input: tool.input, name: 'write', output: 'written', isError: false,
} }
async function restore(openAI, events) {
  const data = Buffer.from(events.map(event => 'data: ' + JSON.stringify(event) + '\n\n').join(''))
  globalThis.session = { messages: [{ id: 'ask', role: 'user' }, { id: 'reply', role: 'assistant', status: 'streaming',
    blocks: [], toolResults: [result.result] }] }
  let ack = false
  globalThis.bridge = async (method, { offset }) => {
    if (method === 'checkpoint.list') {return [{ session: 'chat', reply: 'reply', openAI, at: 123 }]}
    if (method === 'checkpoint.ack') {ack = true; return}
    assert.equal(method, 'checkpoint.read')
    return { chunk: data.subarray(offset, offset + 7).toString('base64'), done: offset + 7 >= data.length }
  }
  const ids = await recoverSessions()
  assert.ok(ack)
  return { ids, reply: globalThis.session.messages.at(-1) }
}

for (const openAI of [false, true]) {
  test('interruption keeps unknown outcomes distinct · openAI=' + openAI, async () => {
    const { reply, ids } = await restore(openAI, [tool])
    assert.deepEqual(ids, ['chat'])
    assert.equal(reply.status, 'stopped')
    assert.match(reply.recovery.unknown[0], /测试/)
    const saved = await restore(openAI, [tool, { ...tool, status: 'done' }, result])
    assert.equal(saved.reply.toolResults.length, 1)
    assert.deepEqual(saved.reply.recovery.unknown, [])
  })
  test('completed checkpoint never starts a second turn · openAI=' + openAI, async () => {
    const terminal = openAI ? { choices: [{ finish_reason: 'stop', delta: { content: 'end' } }] } : { type: 'message_stop' }
    const { reply, ids } = await restore(openAI, [tool, result, terminal])
    assert.equal(reply.status, 'done')
    assert.deepEqual(ids, [])
  })
}
test('automatic goal rounds respect pause and cap', () => {
  const active = { phase: 'active', activation: 'armed', revision: 1, roundsStarted: 0, maxGoalRounds: 1 }
  const first = nextRound(active)
  assert.equal(first.roundsStarted, 1)
  assert.equal(nextRound(first).phase, 'blocked')
  assert.equal(nextRound({ ...active, activation: 'disarmed' }).roundsStarted, 0)
})

test('a surviving service is reattached without reading or acknowledging its live log', async () => {
  globalThis.session = { messages: [{ id: 'reply', role: 'assistant', status: 'streaming' }] }
  globalThis.bridge = async (method) => {
    assert.equal(method, 'checkpoint.list')
    return [{ session: 'chat', reply: 'reply', request: 'still-running', openAI: true, at: 1 }]
  }
  const live = []
  assert.deepEqual(await recoverSessions(live), [])
  assert.equal(live[0].request, 'still-running')
})

const { canWakeJob } = await import('../src/services/chat/jobWake.ts')
const jobRequest = { role: 'user', id: 'u' }
const jobReply = { role: 'assistant', id: 'r', status: 'done', stopReason: 'end_turn' }

test('job wake requires a successful turn on the launching branch', () => {
  assert.equal(canWakeJob([jobRequest, jobReply], 'r'), true)
  assert.equal(canWakeJob([jobRequest, jobReply], 'another-branch'), false)
  for (const patch of [{ status: 'stopped' }, { status: 'error' }, { status: 'streaming' },
    { stopReason: 'max_tokens' }, { recovery: {} }]) {
    assert.equal(canWakeJob([jobRequest, { ...jobReply, ...patch }], 'r'), false)
  }
  assert.equal(canWakeJob([{ ...jobRequest, origin: 'recovery' }, jobReply], 'r'), false)
})

test('job wake stops after four automatic turns until new human input', () => {
  const history = [jobRequest, jobReply]
  for (let i = 0; i < 4; i++) {
    assert.equal(canWakeJob(history, 'r'), true)
    history.push({ ...jobRequest, origin: 'job' }, { ...jobReply, id: 'wake-' + i })
  }
  assert.equal(canWakeJob(history, 'r'), false)
  assert.equal(canWakeJob([...history, jobRequest, jobReply], 'r'), true)
})
