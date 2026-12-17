import {test} from 'node:test'
import assert from 'node:assert/strict'
import {typescript} from './typescript.mjs'
typescript()

const {sessionIndex,createSessionIndex} = await import('../src/services/chat/sessionIndex.ts')
const {createInbox} = await import('../src/services/chat/pendingTurns.ts')
const source = {
  id:'main', title:'Title',createdAt:1,updatedAt:3,workspaceId:'ws',rootMessageId:'u',
  messages:[
    {id:'u',parentId:null,role:'user',createdAt:1,selectedChildId:'b',content:'prompt',files:[{serverId:'private-image'}]},
    {id:'a',parentId:'u',role:'assistant',createdAt:2,status:'done',blocks:[{type:'text',text:'old'}]},
    {id:'b',parentId:'u',role:'assistant',createdAt:3,status:'done',
      blocks:[{type:'thinking',thinking:'private-thought'},{type:'text',text:'new'},
        {type:'text',text:'private-template',isTemplate:true}],
      agentContext:[{source:'system',text:'private-system'}],
      toolResults:[{id:'1',name:'read',input:'{}',output:'hello',imageRef:'private-image-ref'}]},
  ],
}
test('index projects only public text, records and branch links, including a previous version', () => {
  const events = sessionIndex(source)
  assert.equal(JSON.stringify(events).includes('private'),false)
  assert.deepEqual(events.map(e=>e.text),['Title','prompt','old','{}','hello','new'])
  assert.deepEqual(events.map(e=>e.surface),['log-only','current','shadowed','current','current','current'])
  assert.deepEqual(events.map(e=>e.previous),[undefined,undefined,1,1,3,4])
  assert.deepEqual(events.map(e=>e.seq),[0,1,2,3,4,5])
})

test('sync caches each immutable revision, refreshes live records and respects abort and clear', async () => {
  const index = createSessionIndex()
  const changes = []
  const ctl = new AbortController()
  const sessions = [source,{...source,id:'other'}]
  const sync = () => index.sync('ws','main',sessions,()=>false,async id=>sessions.find(s=>s.id===id),
    async (_,id,revision)=>changes.push({id,revision}),ctl.signal)
  const first = await sync()
  const next = await sync()
  assert.notEqual(first[0].revision,next[0].revision)
  assert.equal(first[1].revision,next[1].revision)
  assert.equal(changes.length,3)
  index.clear('other')
  assert.notEqual((await sync())[1].revision,next[1].revision)
  ctl.abort()
  await assert.rejects(sync(),/abort/i)
  assert.equal(changes.length,5)
})

test('busy inboxes retain order, notifications coalesce, failed acknowledgements can be retried', async () => {
  const records = [{session:'a',id:'a1'},{session:'a',id:'a2'},{session:'b',id:'b1'}]
  const seen = new Set()
  let busy = true, fail = false
  const refresh = createInbox(async()=>[...records],async entry=>{
    if (busy && entry.session === 'a') return false
    seen.add(entry.id)
    return true
  },async id=>{
    if(fail) throw Error('interrupted')
    records.splice(records.findIndex(r=>r.id===id),1)
  })
  await Promise.all([refresh(),refresh(),refresh()])
  assert.deepEqual([...seen],['b1'])
  busy = false
  fail = true
  await assert.rejects(refresh(),/interrupted/)
  assert.equal(records.length,2)
  fail = false
  await refresh()
  assert.deepEqual([...seen],['b1','a1','a2'])
  assert.equal(records.length,0)
})

test('an acknowledgement failure blocks only that session and never re-accepts saved items', async () => {
  const pending = ['a1','a2','b1','c1'].map(id=>({id,session:id[0]}))
  const accepted=[], acknowledged=[], scheduled=[]
  let now=100, fail=true
  const refresh=createInbox(async()=>[...pending],async item=>{
    accepted.push(item.id)
    return item.id==='c1'?'discard':true
  }, async (id, delivered)=>{
    if (fail && ['a1','c1'].includes(id)) throw Error('ack failed')
    acknowledged.push([id,delivered])
    pending.splice(pending.findIndex(item=>item.id===id),1)
  }, delay=>scheduled.push(delay),()=>now)
  await assert.rejects(Promise.all([refresh(),refresh()]), /ack failed/)
  assert.deepEqual(accepted,['a1','b1','c1'])
  assert.deepEqual(acknowledged,[['b1',true]])
  assert.deepEqual(scheduled,[1000])
  pending.push({id:'d1',session:'d'})
  now+=450
  await refresh()
  assert.deepEqual(accepted,['a1','b1','c1','d1'])
  assert.equal(scheduled.at(-1),550)
  now+=550
  await assert.rejects(refresh(),/ack failed/)
  assert.equal(scheduled.at(-1),2000)
  fail=false
  now+=2000
  await refresh()
  assert.deepEqual(accepted,['a1','b1','c1','d1','a2'])
  assert.deepEqual(acknowledged,[['b1',true],['d1',true],['a1',true],['a2',true],['c1',false]])
  assert.equal(pending.length,0)
  assert.equal(scheduled.at(-1),undefined)
})

test('failed acceptance and listing use bounded retry without starving unrelated sessions', async () => {
  let now=0, delay, available=false
  const pending=[{session:'a',id:'a1'},{session:'a',id:'a2'},{session:'b',id:'b1'}]
  const accepted=[]
  const refresh=createInbox(async()=>{
    if (!available) throw Error('offline')
    return pending.slice()
  },async item=>{
    if (item.id==='a1') throw Error('cannot save')
    accepted.push(item.id)
    return true
  }, async id=>{pending.splice(pending.findIndex(item=>item.id===id),1)}, d=>{delay=d},()=>now)
  await assert.rejects(refresh(),/offline/)
  assert.equal(delay,1000)
  available=true
  for (let i=0;i<10;i++) {
    await assert.rejects(refresh(),/cannot save/)
    assert.equal(delay,Math.min(1000*2**i,60000))
    now+=delay
  }
  assert.deepEqual(accepted,['b1'])
  pending.shift() // removed at source while waiting
  await refresh()
  assert.deepEqual(accepted,['b1','a2'])
  assert.equal(delay,undefined)
})
