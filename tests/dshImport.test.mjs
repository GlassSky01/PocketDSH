import assert from 'node:assert/strict'
import { test } from 'node:test'
import { strToU8, zipSync } from 'fflate'
import { typescript } from './typescript.mjs'

typescript({
  '../describe.js': 'export const describeReply = () => undefined',
  '../../../i18n/index.js': 'export const translate = key => key',
  '../contextCompaction.js': 'export const textTokens = text => text.length',
})

const { readDshArchive, instantiateDshImport } = await import('../src/services/chat/history/dshArchive.ts')
const { indexSessionLinks } = await import('../src/services/chat/sessionRelations.ts')
const { readSessionFile } = await import('../src/services/chat/history/schema.ts')
const { toSessionFile } = await import('../src/services/chat/history/toArchive.ts')
const { toLocalSession } = await import('../src/services/chat/history/toLocal.ts')
const file = (entries) => new File([zipSync(entries)], 'dsh-session-example.zip')
const log = (id, parentSession, {image, interrupted} = {}) => {
  const events = [
    ['turn/start', {}],
    ['user/message', {source: {kind: parentSession ? 'agent-message' : 'user'},
      content: [{type:'text',text: 'task ' + id}, ...(image
        ? [{type:'image',attachment:{attachmentId:image,mediaType:'image/png',bytes:8}}] : [])]}],
    ['assistant/message', {message:{content:[{type:'text',text:'result for ' + id}]}}],
  ]
  if (!interrupted) {events.push(['turn/end',{reason:{kind:'completed'}}])}
  if (parentSession) {events.unshift(['subagent/descriptor', {label: 'Agent ' + id, mode:'continuable'}])}
  return strToU8([
    {type:'session',version:4,id,origin:parentSession ? 'subagent' : 'main',parentSession,createdAt:100},
    ...events.map(([type, data],seq)=>({type,seq,time:101+seq,surfaceOp:'append',data})),
  ].map(e=>JSON.stringify(e)).join('\n') + '\n')
}
const root = 'session.v4.jsonl'
const entry = id => 'subagents/' + id + '/' + root

test('flat DSH paths rebuild a nested tree in any order, sharing images and keeping stopped turns inert', async () => {
  const data = await readDshArchive(file({
    [root]: log('main', undefined, {image: 'common'}),
    [entry('b')]: log('b','a', {image: 'common', interrupted:true}),
    [entry('a')]: log('a','main', {image: 'lost'}),
    'media/common.png': new Uint8Array([137,80,78,71,13,10,26,10]),
  }))
  assert.equal(data.children.length, 2)
  assert.equal(data.missingAttachments, 1)
  assert.equal(data.files.length, 1)
  assert.equal(data.skippedChildren, 0)
  const first = instantiateDshImport(data, 'one','A')
  const second = instantiateDshImport(data, 'two','B')
  assert.notEqual(first.id,second.id)
  assert.notEqual(first.files[0].id,second.files[0].id)
  for (const tree of [first,second]) {
    const [parent,a,b] = tree.sessions
    assert.equal(a.relation.parentId, parent.id)
    assert.equal(b.relation.parentId,a.id)
    assert.equal(a.title,'Agent a')
    assert.equal(a.messages[0].content,'task a')
    assert.equal(a.messages[1].status,'done')
    assert.equal(b.messages[1].status,'stopped')
    assert.equal(b.messages[0].files[0].id,tree.files[0].id)
    assert.equal(b.messages[0].files[0].id,parent.messages[0].files[0].id)
    assert.equal(b.workspaceId,parent.workspaceId)
    const links = indexSessionLinks([...first.sessions,...second.sessions])
    assert.deepEqual(links.get(a.id).children,[b])
    assert.equal(links.get(b.id).parent.id,a.id)
    for (const session of tree.sessions) {
      const archived = toSessionFile(session, () => null)
      const restored = toLocalSession(readSessionFile(JSON.parse(JSON.stringify(archived)))).session
      assert.deepEqual(restored.relation, session.relation)
    }
  }
})

test('a missing parent, cycle, bad name, broken or unknown log cannot graft onto an existing chat', async () => {
  const data = await readDshArchive(file({
    [root]: log('root'),
    [entry('bad')]: strToU8('invalid'),
    [entry('a')]: log('a','b'),
    [entry('b')]: log('b','a'),
    [entry('c')]: log('c','absent'),
    [entry('e')]: log('wrong','root'),
    'subagents/old/session.v2.jsonl': log('old','root'),
    [entry('valid')]: log('valid','root'),
  }))
  assert.equal(data.skippedChildren,6)
  assert.equal(data.children.length,1)
  const [a,b] = instantiateDshImport(data, 'one','new').sessions
  assert.equal(indexSessionLinks([b]).size,0)
  assert.equal(indexSessionLinks([a,{...b,workspaceId:'another'}]).size,0)
  assert.equal(indexSessionLinks([{...a,relation:{parentId:b.id}},b]).size,0)
})

test('legacy root-only ZIP still imports, invalid root and oversized trees fail explicitly', async () => {
  const data = await readDshArchive(file({[root]:log('root')}))
  assert.equal(data.children.length,0)
  assert.equal(data.session.messages[1].status,'done')
  await assert.rejects(readDshArchive(file({[root]:strToU8('err')})),/dshImportInvalid/)
  await assert.rejects(readDshArchive(file({[root]:log('root'), ...Object.fromEntries(
    Array.from({length:257},(_,i)=>[entry(i),log(String(i),'root')]))})), /dshImportTooLarge/)
})
