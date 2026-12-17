import { test } from 'node:test'
import assert from 'node:assert/strict'
import { runWorkflow } from './workflow.mjs'

test('independent pipeline stages can advance before slower siblings and preserve input order', async () => {
  const pending = []
  const waves = []
  const logs = []
  const result = await runWorkflow({
    script: 'phase("review"); const lines = await pipeline(args.items, x => agent(x), (x, item, i) => agent(x+item+i)); log("done"); return lines',
    args: { items: ['slow', 'fast'] },
  }, async (op, body) => {
    assert.equal(op, 'workflow')
    const batch = JSON.parse(body)
    logs.push(...batch.logs)
    if (batch.done) return []
    waves.push(batch.starts.map(start => start.prompt))
    for (const start of batch.starts) assert.equal(start.opts.phase, 'review')
    pending.push(...batch.starts)
    const { id, prompt } = pending.pop()
    return [{ id, value: prompt.toUpperCase() }]
  })
  assert.deepEqual(waves, [['slow', 'fast'], ['FASTfast1'], [], ['SLOWslow0']])
  assert.deepEqual(logs, ['[review]', 'done'])
  assert.deepEqual(result.result, ['SLOWSLOW0', 'FASTFAST1'])
})

test('parallel awaits all thunks and local stage failures drop only one item', async () => {
  const value = await runWorkflow({ script: [
    'const a = await parallel([() => agent("one", {label:"a", schema:{type:"object"}}),',
    '() => agent("two"), () => { throw Error() }]);',
    'const b = await pipeline([1,2,3], x => {if (x === 2) throw Error(); return x}, x => x*2);',
    'return [a,b,typeof fetch,typeof process,typeof document,typeof setTimeout,typeof require];',
  ].join('\n') }, async (_, data) => {
    const { starts } = JSON.parse(data)
    assert.equal(starts.length, 2)
    assert.equal(starts[0].opts.label, 'a')
    return [{ id: 2, value: null }, { id: 1, value: { a: 'yes' } }]
  })
  assert.deepEqual(value.result, [[{ a: 'yes' }, null, null], [2, null, 6], ...Array(5).fill('undefined')])
})

test('malformed hooks, unawaited children, blocked promises and excess nesting fail without dispatch', async () => {
  for (const [script, pattern] of [
    ['return parallel([()=>agent("abc", {typo:1})])', /agent option/],
    ['return pipeline([1],()=>agent("a",{schema:{type:"number"}}))', /object schema/],
    ['return parallel([1])', /functions/],
    ['agent("not awaited"); return 1', /Await/],
    ['return new Promise(()=>{})', /progress/],
    ['let o = {}; for (let n=0;n<70;n++) o={o}; return o', /complex/],
    ['return parallel(Array.from({length:65},()=>()=>agent("a")))', /cap/],
    ['return "a".repeat(70000)', /oversized/],
    ['return 1n', /bigint/i],
    ['while(true){}', /interrupted/],
    ['return (()=>{})', /invalid/i],
    ['return Promise.resolve().then(function spin(){ return Promise.resolve().then(spin) })', /promise limit|interrupted/],
  ]) await assert.rejects(runWorkflow({ script }, async () => { throw Error('Unexpected dispatch') }), pattern)
})
