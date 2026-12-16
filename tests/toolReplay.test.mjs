// Run with node --test tests/toolReplay.test.mjs (Node 24).
import assert from 'node:assert/strict'
import { registerHooks } from 'node:module'
import { test } from 'node:test'

registerHooks({
  resolve(specifier, context, next) {
    return next(specifier === './agentContext.js' ? './agentContext.ts' : specifier, context)
  },
})
const { toRequestMessages } = await import('../src/services/chat/reply.ts')
const { openAIMessages } = await import('../src/services/api/openAIMessages.ts')
const user = { role: 'user', content: 'first', files: [] }
const tool = (id, step, name) => ({
  id, activityId: step + ':' + id, name, input: '{"path":"."}', output: id + ' result', isError: id === 'b',
})
const tools = [tool('a', 0, 'glob'), tool('b', 0, 'grep'), tool('c', 1, 'read')]
const reply = {
  role: 'assistant', status: 'done', toolResults: [tools[1], tools[0], tools[2]],
  blocks: [
    { type: 'text', text: 'before' },
    ...tools.map(({ activityId, name, isError }) => ({
      type: 'pocketdsh_tool', id: activityId, name, status: isError ? 'failed' : 'done',
    })),
    { type: 'text', text: 'after' },
  ],
  contextInjections: [{ beforeBlock: 3, clockStep: 2, text: 'clock' }],
}
const replay = (turn, native = true) => toRequestMessages([user, turn], { ...user, content: 'next' },
  undefined, false, undefined, undefined, undefined, undefined, native)

test('Messages keeps parallel calls in activity order and preserves clock boundaries', () => {
  const messages = replay(reply)
  assert.equal(messages[0].content, 'first')
  assert.deepEqual(messages[1].content.map((part) => part.id ?? part.text), ['before', 'a', 'b'])
  assert.deepEqual(messages[2].content.map((part) => part.tool_use_id), ['a', 'b'])
  assert.equal(messages[2].content[1].is_error, true)
  assert.equal(messages[3].content, 'clock')
  assert.equal(messages[4].content[0].id, 'c')
  assert.equal(messages[5].content[0].tool_use_id, 'c')
  assert.equal(messages[6].content[0].text, 'after')
  assert.equal(messages[7].content, 'next')
})

test('Chat Completions keeps tool roles, JSON arguments and failures', () => {
  const messages = openAIMessages(replay(reply))
  assert.deepEqual(messages.map((m) => m.role),
    ['user', 'assistant', 'tool', 'tool', 'user', 'assistant', 'tool', 'assistant', 'user'])
  assert.equal(messages[1].tool_calls[0].function.arguments, tools[0].input)
  assert.equal(messages[3].tool_call_id, 'b')
  assert.match(messages[3].content, /Tool reported an error/)
  assert.equal(messages[5].content, null)
})

test('truncated inputs, legacy results and text-only routes fall back without duplicate output', () => {
  const messages = replay({ ...reply, toolResults: [
    { ...tools[0], input: '{' }, { ...tools[1], activityId: undefined }, tools[2],
  ] })
  assert.match(messages[0].content, /a result/)
  assert.match(messages[0].content, /b result/)
  assert.doesNotMatch(messages[0].content, /c result/)
  assert.equal(JSON.stringify(messages).split('c result').length, 2)
  assert.match(replay(reply, false)[0].content, /agent-history/)
})

test('only paired image references travel on the native side channel', () => {
  const image = { ...tool('pic', 0, 'read_image'), imageRef: 'private-ref' }
  const turn = { ...reply, contextInjections: [], toolResults: [image],
    blocks: [{ type: 'pocketdsh_tool', id: image.activityId, name: image.name, status: 'done' }] }
  const refs = []
  const messages = toRequestMessages([user, turn], user, undefined, false, undefined, undefined,
    undefined, undefined, true, refs)
  assert.deepEqual(refs, [{ id: 'pic', ref: 'private-ref' }])
  assert.doesNotMatch(JSON.stringify(messages), /private-ref/)
  assert.doesNotMatch(JSON.stringify(replay(turn, false)), /private-ref/)
  const unmatched = []
  toRequestMessages([user, { ...turn, blocks: [] }], user, undefined, false, undefined, undefined,
    undefined, undefined, true, unmatched)
  assert.deepEqual(unmatched, [])
})
