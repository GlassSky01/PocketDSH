import assert from 'node:assert/strict'
import { test } from 'node:test'
import { runPlugin } from './plugin.mjs'

const invoke = (body, args = {}, state = {}) => runPlugin({body,args,state,context:{role:'subagent'}})
test('local tools copy JSON values and keep no ambient capabilities or globals', async () => {
  const original = {n: 4}
  const result = await invoke('globalThis.privateValue=3; state.n += args.x; return [context.role, state.n]', {x:2},original)
  assert.deepEqual(result, {output:'["subagent",6]',state:{n:6}})
  assert.equal(original.n,4)
  const check = await invoke('return [typeof privateValue, typeof process, typeof fetch, typeof window, typeof require, typeof Worker]')
  assert.deepEqual(JSON.parse(check.output),Array(6).fill('undefined'))
  assert.equal((await invoke('return args.value',{value:'"quoted"\nline two 你好'})).output,'"quoted"\nline two 你好')
})
test('failed tools cannot mutate caller state, hang the worker or return unbounded results', async () => {
  const state = {ok:true}
  await assert.rejects(invoke('state.ok=false; throw Error("stop")',{},state),/stop/)
  assert.equal(state.ok,true)
  await assert.rejects(invoke('return "x".repeat(140000)'),/oversized/)
  await assert.rejects(invoke('state.big="x".repeat(9000); return 1'),/plugin state/)
  await assert.rejects(invoke('return Promise.resolve(true)'),/synchronous/)
  await assert.rejects(invoke('while(true){}'),/interrupt/i)
})
