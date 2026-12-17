import assert from 'node:assert/strict'
import { test } from 'node:test'
import { readLocalAgentEvent } from '../src/services/api/parseEvent.ts'
import { sortedChanges } from '../src/services/chat/workspaceChanges.ts'

const update = (path, added) => ({ state: 'text', path, added, deleted: 0 })
const notice = (changes) => readLocalAgentEvent({
  type: 'pocketdsh_context',
  context: { id: 'job', at: 1, text: 'done', source: { kind: 'tool-jobs' }, workspaceChanges: changes },
}).context

test('shell completion notices validate and display changes without a foreground result', () => {
  const context = notice([update('note', 3), null, update('invalid', -2)])
  const files = sortedChanges({ blocks: [], contextInjections: [{ ...context, beforeBlock: 0 }] })
  assert.deepEqual(files.map((f) => [f.path, f.added]), [['note', 3]])
})

test('foreground and background changes merge in conversation order including reverts', () => {
  const context = notice([update('a', 2), update('b', 5), { state: 'unchanged', path: 'c' }])
  const files = sortedChanges({
    blocks: ['first', 'last'].map((id) => ({ type: 'pocketdsh_tool', id })),
    contextInjections: [{ ...context, beforeBlock: 1 }],
    toolResults: [
      { activityId: 'first', workspaceChanges: [update('a', 1), update('c', 2)] },
      { activityId: 'last', workspaceChange: update('b', 6) },
    ],
  })
  assert.deepEqual(files.map((f) => [f.path, f.added]), [['a', 2], ['b', 6]])
})
