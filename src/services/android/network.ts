import { syncQuestions, type QuestionBatch } from './questions.js'
import { callAndroid, isAndroidApp } from './bridge.js'
import type { WorkspaceInstructionState } from '../api/types.js'
import type { RequestClock } from '../chat/timeContext.js'

type Packet = {
  waiting?: boolean
  question?: QuestionBatch
  response?: { status: number; contentType: string }
  chunk: string
  done: boolean
}

export type AndroidCompactionPolicy = {
  window: number
  threshold: number
  retain: number
  summaryLimit: number
}

export type AndroidFileTools = {
  id?: string
  sharedStorage: boolean
  compaction?: AndroidCompactionPolicy
  instructions?: WorkspaceInstructionState
  baselineVisible?: boolean
  instructionNotes?: string[]
  instructionDirectory?: string
  outputRefs?: string[]
  fileObservation?: { session: string; reply: string; parent?: string }
  goal?: import('../chat/types.js').Goal
  origin?: 'user' | 'goal' | 'recovery' | 'job' | 'relay' | 'schedule'
  shell?: boolean
  jobReplies?: string[]
  checkpoint?: boolean
  runId?: string
  filePolicy?: import('../agentSettings.js').FilePolicy
  imageInput?: boolean
  imageRefs?: { id: string; ref: string }[]
  skillCatalog?: string
  skillUserText?: string
  searchTimeoutMs?: number
  sampleOverCapGlobResults?: boolean
  schedules?: import('../chat/schedules.js').ScheduleSettings
  collaboration?: import('../chat/types.js').Collaboration & {
    provider: string; models: string[]; efforts: string[]
  }
  sessionIndex?: import('../chat/sessionIndex.js').IndexedSession[]
  plugins?: ReturnType<typeof import('../agentPlugins.js').activePlugins>
  mcpServers?: import('../agentSettings.js').McpRequestServer[]
  clock?: RequestClock
  runtimeContext?: { text: string; sections: unknown; retained: boolean }
}
export type AndroidRequestInit = RequestInit & {
  auxiliary?: boolean
  workspace?: AndroidFileTools & { openAI: boolean }
}

const pause = () => new Promise<void>((resolve) => window.setTimeout(resolve, 100))

export const fetchWithAndroid = async (
  url: string,
  init: AndroidRequestInit,
  existing?: { request: string; session: string },
): Promise<Response> => {
  if (!isAndroidApp || (init.body != null && typeof init.body !== 'string')) {
    return fetch(url, init)
  }

  const { signal } = init
  signal?.throwIfAborted()
  const id = existing?.request ?? crypto.randomUUID()
  const headers = new Headers(init.headers)
  const session = existing?.session ?? init.workspace?.fileObservation?.session
  let released = false
  let started = false
  const release = () => {
    if (!released && started) {
      released = true
      if (session) {syncQuestions(session, id)}
      signal?.removeEventListener('abort', release)
      void callAndroid('network.release', { id }).catch(() => {})
    }
  }
  signal?.addEventListener('abort', release, { once: true })

  let knownToken: string | undefined
  let offset = 0
  const poll = async () => {
    signal?.throwIfAborted()
    const packet = await callAndroid<Packet>('network.poll', { id, offset, knownToken })
    if (session && !released && !packet.waiting) {
      knownToken = packet.question?.token
      syncQuestions(session, id, packet.question)
    }
    return packet
  }
  try {
    // Mark it pending before invoking the bridge so AbortSignal can cancel a scheduled request.
    started = true
    if (!existing) {
      await callAndroid('network.start', {
        id,
        url,
        method: init.method ?? 'GET',
        headers: Object.fromEntries(headers),
        body: init.body ?? '',
        foreground: !init.auxiliary && !!headers.get('Accept')?.includes('text/event-stream'),
        workspace: init.workspace,
      })
    }
    let first: Packet | undefined = await poll()
    while (!first.response && !first.done) {
      await pause()
      first = await poll()
    }
    const response = first.response
    if (!response) {
      throw new Error('The Android request ended before sending a response.')
    }
    const options: ResponseInit = {
      status: response.status,
      headers: response.contentType ? { 'Content-Type': response.contentType } : undefined,
    }
    if ([204, 205, 304].includes(response.status)) {
      release()
      return new Response(null, options)
    }
    const stream = new ReadableStream<Uint8Array>({
      async pull(controller) {
        try {
          let packet = first ?? (await poll())
          first = undefined
          while (!packet.chunk && !packet.done) {
            await pause()
            packet = await poll()
          }
          if (packet.chunk) {
            const bytes = Uint8Array.from(atob(packet.chunk), (char) => char.charCodeAt(0))
            offset += bytes.length
            controller.enqueue(bytes)
          }
          if (packet.done) {
            release()
            controller.close()
          }
        } catch (error) {
          release()
          controller.error(signal?.aborted ? signal.reason : error)
        }
      },
      cancel: release,
    })
    return new Response(stream, options)
  } catch (error) {
    release()
    throw signal?.aborted ? signal.reason : error
  }
}
