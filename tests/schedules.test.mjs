import { test } from 'node:test'
import assert from 'node:assert/strict'
import { calendarAvailable, makeRule, editorRule, matchesTarget, newScheduleSession, scheduleZone } from '../src/services/chat/schedules.ts'
import { createInbox } from '../src/services/chat/pendingTurns.ts'

test('the calendar editor round trips standard choices and preserves advanced recurrence text', () => {
  const at = '2028-02-29T08:25'
  for (const zone of ['Asia/Shanghai', 'UTC', 'America/New_York']) {
    for (const frequency of ['once','daily','weekly','monthly']) {
      const rule = makeRule(at, frequency, zone, '')
      assert.deepEqual(editorRule(rule, 'Asia/Tokyo', 0), {at, frequency, zone})
      assert.match(rule, zone === 'UTC' ? /082500Z\n/ : /082500\n/)
    }
  }
  const custom = 'DTSTART:20260601T040000Z\nRRULE:FREQ=MONTHLY;BYDAY=-1TU'
  const editor = editorRule(custom, 'Asia/Shanghai', 0)
  assert.equal(editor.frequency, 'custom')
  assert.equal(editor.at,'1970-01-01T08:15')
  assert.equal(makeRule('', editor.frequency, editor.zone, custom), custom)
  assert.equal(makeRule('', 'once', 'UTC', ''), '')
})

test('Android fixed-offset browser zones produce valid and explicit calendar zones', () => {
  for (const alias of ['+00:00','-00:00','UTC','GMT','Etc/UTC']) {
    const {at,zone,frequency} = editorRule(undefined,alias,0)
    assert.equal(zone,'UTC')
    assert.equal(makeRule(at,frequency,zone,''),'DTSTART:19700101T001500Z\nRRULE:FREQ=DAILY;COUNT=1')
  }
  assert.equal(scheduleZone('+08:00'),'Etc/GMT-8')
  assert.equal(scheduleZone('-05:00'),'Etc/GMT+5')
  assert.equal(editorRule(undefined,'+05:30',0).zone,'UTC')
})

test('only a reserved new target may create a chat, without escalating privileges or silently rerouting', () => {
  const modelSelection = {providerId:'p1',modelId:'demo'}
  const task = {origin:'schedule',session:'new-session',owner:'original',workspace:'a',title:'Task',
    targetKind:'new_once',filePolicy:'danger-full-access',modelSelection,presetId:'preset'}
  const chat = newScheduleSession(task,'root',100)
  assert.equal(chat.filePolicy,'ask')
  assert.equal(chat.workspaceId,'a')
  assert.equal(chat.id,'new-session')
  assert.equal(chat.presetId,'preset')
  assert.equal(matchesTarget(task,modelSelection),true)
  assert.equal(matchesTarget(task,{...modelSelection,providerId:'p2'}),false)
  assert.equal(matchesTarget(task,{...modelSelection,modelId:'fallback'}),false)
  assert.equal(newScheduleSession({...task,origin:'relay'},'root',100),undefined)
  assert.equal(newScheduleSession({...task,targetKind:'session'},'root',100),undefined)
  const scoped = newScheduleSession({...task,targetKind:'new',workspace:'',filePolicy:'read-only'},'root',100)
  assert.equal(scoped.filePolicy,'read-only')
  assert.equal(scoped.workspaceId,'root')
})

test('calendar tools and inbox agree on workspace binding, archived chats and child sessions', () => {
  const chat = {workspaceId:'project'}
  assert.equal(calendarAvailable(chat, 'project', 'root'),true)
  assert.equal(calendarAvailable(chat, undefined, 'root'),false)
  assert.equal(calendarAvailable(chat, 'other', 'root'),false)
  assert.equal(calendarAvailable({workspaceId:'root'}, undefined, 'root'),true)
  assert.equal(calendarAvailable({}, undefined, 'root'),true)
  assert.equal(calendarAvailable({...chat,archived:true}, 'project', 'root'),false)
  assert.equal(calendarAvailable({...chat,relation:{parentId:'p'}}, 'project', 'root'),false)
  assert.equal(calendarAvailable(undefined, undefined, 'root'),false)
})

test('rejected destinations are discarded without counting as a delivery', async () => {
  const receipts = []
  const run = createInbox(async () => [{id:'a',session:'one'},{id:'b',session:'two'},{id:'c',session:'three'}],
    async entry => entry.id === 'a' ? 'discard' : entry.id === 'b',
    async (id, delivered) => {receipts.push([id, delivered])})
  await run()
  assert.deepEqual(receipts,[['a',false],['b',true]])
})
