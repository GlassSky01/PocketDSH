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
const { recoverSessions, checkpointBase, replayStart, interruptedReply } = await import('../src/services/chat/recovery.ts')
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

for (const openAI of [true, false]) {
  test('continuation uses its own boundary across repeated interruptions · openAI=' + openAI, async () => {
    const base = checkpointBase({
      id: 'reply', role: 'assistant', status: 'pending', prefix: true, earlierUsage: { output_tokens: 7 },
      blocks: [{ type: 'text', text: '开头' }], stepMetrics: [{ llmMs: 17 }],
      instructionNotes: [{ id: 'previous' }], contextInjections: [{ id: 'time' }],
    }, 'current', true)
    const dirty = { ...base, status: 'streaming', blocks: [...base.blocks, { type: 'text', text: '旧增量' }],
      contextInjections: [...base.contextInjections, { id: 'old' }], stepMetrics: [...base.stepMetrics, { llmMs: 55 }] }
    globalThis.session = { messages: [{ role: 'user', id: 'u' }, dirty] }
    const frame = openAI ? { choices: [{ delta: { content: '新内容📂' } }] } :
      { type: 'content_block_start', index: 0, content_block: { type: 'text', text: '新内容📂' } }
    const bytes = Buffer.from('data: ' + JSON.stringify(frame) + '\n\n')
    const ack = []
    globalThis.bridge = async (method, args) => {
      if (method === 'checkpoint.list') return ['stale', 'current'].map(runId =>
        ({ session: 'chat', reply: 'reply', openAI, at: 777, runId }))
      if (method === 'checkpoint.ack') { ack.push(args.runId); return }
      assert.equal(args.runId, 'current')
      const offset = args.offset
      return { chunk: bytes.subarray(offset, offset + 3).toString('base64'), done: offset + 3 >= bytes.length }
    }
    assert.deepEqual(await recoverSessions(), ['chat'])
    assert.deepEqual(ack, ['stale', 'current'])
    const reply = globalThis.session.messages.at(-1)
    assert.deepEqual(reply.blocks.map(item => item.text), ['开头', '新内容📂'])
    assert.equal(reply.prefix, true)
    assert.equal(reply.recovery.continuation, true)
    assert.equal(reply.checkpoint, undefined)
    assert.deepEqual(reply.stepMetrics, base.stepMetrics)
    assert.deepEqual(reply.contextInjections, base.contextInjections)
    assert.deepEqual(reply.instructionNotes, base.instructionNotes)
    assert.deepEqual(reply.earlierUsage, base.earlierUsage)
    const second = checkpointBase(reply, 'later', true)
    assert.deepEqual(replayStart(second).blocks, reply.blocks)
    assert.deepEqual(await recoverSessions(), [])
    const toolReply = interruptedReply({ ...reply, blocks: [...reply.blocks, tool] }, 789)
    assert.equal(toolReply.recovery.continuation, false)
    assert.equal(toolReply.prefix, false)
    assert.equal(toolReply.recovery.unknown.length, 1)
  })
}

test('a log for a different branch restores its reply without scheduling a turn on the selected branch', async () => {
  const selected = { id: 'live', role: 'assistant', status: 'done', blocks: [{ type: 'text', text: '可见分支' }] }
  globalThis.session = { rootMessageId: 'question', messages: [
    { id: 'question', role: 'user', selectedChildId: 'live' }, selected,
    { id: 'other', role: 'assistant', status: 'pending', blocks: [] },
  ] }
  const data = Buffer.from('data: ' + JSON.stringify({ choices: [{ delta: { content: '另一分支' } }] }) + '\n\n')
  globalThis.bridge = async method => {
    if (method === 'checkpoint.list') return [{ session: 'chat', reply: 'other', openAI: true, at: 700 }]
    if (method === 'checkpoint.read') return { chunk: data.toString('base64'), done: true }
    assert.equal(method, 'checkpoint.ack')
  }
  assert.deepEqual(await recoverSessions(), [])
  assert.deepEqual(globalThis.session.messages[1], selected)
  assert.equal(globalThis.session.messages[2].blocks[0].text, '另一分支')
})
