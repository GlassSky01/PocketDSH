import { callAndroid } from '../android/bridge.js'
import { messageEvents } from '../api/client.js'
import { completionEvents } from '../api/modelProviders.js'
import { fromGoalResult } from './goals.js'
import { applyEvent, canContinueReply, getReplyText, settleReply } from './reply.js'
import { getVisibleMessages } from './branches.js'
import * as db from './db.js'
import type { AssistantMessage, Session } from './types.js'

type Checkpoint = { runId?: string; session: string; reply: string; openAI: boolean; at: number; request?: string }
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

export const acknowledge = (session: string, reply: string, runId?: string) =>
  Promise.all([true, false].map((openAI) => callAndroid('checkpoint.ack', { session, reply, openAI, runId }).catch(() => {})))

export function checkpointBase(reply: AssistantMessage, runId: string, continuation: boolean): AssistantMessage {
  return { ...reply, recovery: undefined, checkpoint: {
    runId, continuation, prefix: reply.prefix,
    blocks: reply.blocks.length, steps: reply.stepMetrics?.length ?? 0, tools: reply.toolResults?.length ?? 0,
    contexts: reply.contextInjections?.length ?? 0, instructions: reply.instructionNotes?.length ?? 0,
    workspaceInstructions: reply.workspaceInstructions,
  } }
}

/** Rebuild from the start of this request, retaining earlier continuations. */
export function replayStart(reply: AssistantMessage): AssistantMessage {
  const base = reply.checkpoint
  return {
    ...reply, status: 'pending', recovery: undefined, prefix: base?.prefix ?? reply.prefix,
    blocks: reply.blocks.slice(0, base?.blocks ?? 0), stepMetrics: reply.stepMetrics?.slice(0, base?.steps ?? 0) ?? [],
    toolResults: reply.toolResults?.slice(0, base?.tools ?? 0) ?? [],
    contextInjections: reply.contextInjections?.slice(0, base?.contexts ?? 0) ?? [],
    instructionNotes: reply.instructionNotes?.slice(0, base?.instructions ?? 0) ?? [],
    workspaceInstructions: base?.workspaceInstructions, stopReason: undefined, stopDetails: undefined,
    usage: undefined, error: undefined, completedAt: undefined,
  }
}

export function interruptedReply(reply: AssistantMessage, at: number): AssistantMessage {
  const stopped = settleReply(reply, 'stopped', at)
  const known = new Set(stopped.toolResults?.map((item) => item.activityId))
  const unknown = stopped.blocks.flatMap((block) => block.type === 'pocketdsh_tool' && !known.has(block.id)
    ? [block.name + ' ' + (block.input ?? '')] : [])
  const continuation = !unknown.length && getReplyText(stopped).length > 0 && canContinueReply(stopped)
  return { ...stopped, prefix: continuation, recovery: { unknown, at, continuation } }
}

export async function recoverSessions(live: LiveRun[] = []) {
  const pending: string[] = []
  const checkpoints = await callAndroid<Checkpoint[]>('checkpoint.list', {})
  for (const checkpoint of checkpoints) {
    const { session, reply, openAI, at } = checkpoint
    try {
      const stored = await db.loadSession(session)
      const last = stored?.messages.find((message) => message.id === reply)
      if (stored && last?.role === 'assistant' && last.checkpoint?.runId === checkpoint.runId &&
          (last.status === 'pending' || last.status === 'streaming')) {
        if (checkpoint.request) {
          live.push({ ...checkpoint, request: checkpoint.request })
          continue
        }
        const signal = new AbortController().signal
        const frames = readFrames(checkpoint)
        const events = openAI ? completionEvents(frames, signal) : messageEvents(frames, signal)
        let restored = replayStart(last)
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
        const visible = getVisibleMessages(stored).at(-1)?.id === reply
        complete ||= !failed && !!restored.stopReason && restored.stopReason !== 'tool_use'
        restored = complete ? settleReply(restored, 'done', at) : interruptedReply(restored, at)
        const recovered: Session = { ...stored, goal: visible && goal ? { ...goal, activation: 'disarmed' } : stored.goal, messages: stored.messages.map((m) => m.id === reply ? restored : m) }
        await db.saveSession(recovered)
        if (visible && !complete && !failed) {pending.push(session)}
      }
      await callAndroid('checkpoint.ack', checkpoint)
    } catch (error) {
      db.reportStorageError('restore checkpoint')(error)
    }
  }
  return pending
}
