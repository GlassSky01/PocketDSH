import { callAndroid } from '../android/bridge.js'
import { messageEvents } from '../api/client.js'
import { completionEvents } from '../api/modelProviders.js'
import { fromGoalResult } from './goals.js'
import { applyEvent, settleReply } from './reply.js'
import { getVisibleMessages } from './branches.js'
import * as db from './db.js'
import type { AssistantMessage, Session } from './types.js'

type Checkpoint = { session: string; reply: string; openAI: boolean; at: number; request?: string }
export type LiveRun = Checkpoint & { request: string }
const readFrames = (checkpoint: Checkpoint) => {
  let offset = 0
  return new ReadableStream<Uint8Array>({
    async pull(controller) {
      const { chunk, done } = await callAndroid<{ chunk: string; done: boolean }>('checkpoint.read', { ...checkpoint, offset })
      const bytes = Uint8Array.from(atob(chunk), (c) => c.charCodeAt(0))
      offset += bytes.length
      if (bytes.length) {controller.enqueue(bytes)}
      if (done) {controller.close()}
    },
  })
}

export const acknowledge = (session: string, reply: string) =>
  Promise.all([true, false].map((openAI) => callAndroid('checkpoint.ack', { session, reply, openAI }).catch(() => {})))

export async function recoverSessions(live: LiveRun[] = []) {
  const pending: string[] = []
  const checkpoints = await callAndroid<Checkpoint[]>('checkpoint.list', {})
  for (const checkpoint of checkpoints) {
    const { session, reply, openAI, at } = checkpoint
    try {
      const stored = await db.loadSession(session)
      const last = stored && getVisibleMessages(stored).at(-1)
      if (stored && last?.role === 'assistant' && last.id === reply &&
          (last.status === 'pending' || last.status === 'streaming')) {
        if (checkpoint.request) {
          live.push({ ...checkpoint, request: checkpoint.request })
          continue
        }
        const signal = new AbortController().signal
        const frames = readFrames(checkpoint)
        const events = openAI ? completionEvents(frames, signal) : messageEvents(frames, signal)
        let restored: AssistantMessage = { ...last, blocks: [], stepMetrics: [], toolResults: [],
          contextInjections: [], instructionNotes: [], stopReason: undefined, usage: undefined }
        const indexes = new Map<number, number>()
        let goal = stored.goal
        let complete = false
        let failed = false
        try {
          for await (const event of events) {
            if (event.type === 'pocketdsh_result') {goal = fromGoalResult(event.result) ?? goal}
            restored = applyEvent(restored, event, at, indexes)
            if (event.type === 'message_stop') {complete = true}
          }
        } catch (error) {
          // An interrupted stream normally ends before message_stop. Keep the complete frames.
          if (!(error instanceof Error && 'kind' in error)) {throw error}
          failed = error.kind !== 'interrupted'
        }
        restored = settleReply(restored, complete ? 'done' : 'stopped', at)
        if (!complete) {
          const known = new Set(restored.toolResults?.map((item) => item.activityId))
          const unknown = restored.blocks.flatMap((block) => block.type === 'pocketdsh_tool' && !known.has(block.id)
            ? [block.name + ' ' + (block.input ?? '')] : [])
          restored.recovery = { unknown, at }
          restored.prefix = false
          if (!failed) {pending.push(session)}
        }
        const recovered: Session = { ...stored, goal: goal && { ...goal, activation: 'disarmed' }, messages: stored.messages.map((m) => m.id === reply ? restored : m) }
        await db.saveSession(recovered)
      }
      await callAndroid('checkpoint.ack', checkpoint)
    } catch (error) {
      db.reportStorageError('restore checkpoint')(error)
    }
  }
  return pending
}
