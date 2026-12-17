import { throwIfAborted } from '../../utils/abort.js'
import { getVisibleMessages } from './branches.js'
import type { Session, SessionSummary } from './types.js'

type Event = {
  seq: number
  type: 'session/title' | 'user/message' | 'assistant/message' | 'tool/call' | 'tool/result'
  surface: 'current' | 'shadowed' | 'log-only'
  time: number
  text: string
  message?: string
  previous?: number
  call?: string
  tool?: string
}

/** Project visible content rather than serializing whole messages. Credentials,
 * reasoning, stored image bytes, system prompts and recovery data stay out. */
export function sessionIndex(session: Session) {
  const visible = new Set(getVisibleMessages(session).map(({id}) => id))
  const events: Event[] = []
  const last = new Map<string, number>()
  let previous: number | undefined
  if (session.title) {
    events.push({seq:0,type:'session/title',surface:'log-only',time:session.createdAt,text:session.title})
  }
  for (const message of session.messages) {
    if (message.role === 'assistant' && (message.status === 'pending' || message.status === 'streaming')) {continue}
    const current = visible.has(message.id)
    const surface = current ? 'current' : 'shadowed'
    if (message.parentId !== undefined) {previous = message.parentId === null ? undefined : last.get(message.parentId)}
    const add = (type: Event['type'], text: string, tool?: string, call?: string) => {
      const seq = events.length
      events.push({seq, type, text, surface, time: message.createdAt, message: message.id, previous, tool, call})
      previous = seq
      last.set(message.id,seq)
    }
    if (message.role === 'user') {
      add('user/message', message.content)
    } else {
      for (const result of message.toolResults ?? []) {
        add('tool/call', result.input, result.name, result.id)
        add('tool/result', result.output, result.name, result.id)
      }
      const text = message.blocks.flatMap((block) =>
        block.type === 'text' && !block.isTemplate ? [block.text] : []).join('\n')
      if (text) {add('assistant/message', text)}
    }
  }
  return events
}

export type IndexedSession = Pick<SessionSummary, 'id' | 'title' | 'createdAt' | 'updatedAt' | 'archived'> & {
  parent?: string
  live: boolean
  revision: string
}
type Store = (workspace: string, id: string, revision: string, events: Event[]) => Promise<void>

// Store projections in Android's private cache once per revision. The request
// explicitly lists the authorized ids. Older or missing cache entries fail closed.
export function createSessionIndex() {
  const cached = new Map<string, {workspace: string; summary: SessionSummary; revision: string}>()
  let queue: Promise<unknown> = Promise.resolve()
  return {
    clear(id?: string) {
      if (id) {cached.delete(id)} else {cached.clear()}
    },
    sync(workspace: string, caller: string, summaries: SessionSummary[], live: (id: string) => boolean,
      load: (id: string) => Promise<Session | undefined | null>, store: Store, signal: AbortSignal) {
      const run = async () => {
        const members: IndexedSession[] = []
        for (const summary of summaries) {
          throwIfAborted(signal)
          const {id,title,createdAt,updatedAt,archived,relation} = summary
          const entry = cached.get(id)
          let revision = entry?.revision
          if (!revision || entry?.workspace !== workspace || entry.summary !== summary || id === caller || live(id)) {
            const session = await load(id)
            throwIfAborted(signal)
            if (!session || session.workspaceId !== summary.workspaceId) {continue}
            revision = crypto.randomUUID()
            await store(workspace,id,revision,sessionIndex(session))
            cached.set(id,{summary,workspace,revision})
          }
          members.push({id,title,createdAt,updatedAt,archived,parent:relation?.parentId,live:live(id),revision})
        }
        return members
      }
      const pending = queue.then(run,run)
      queue = pending.then(() => undefined, () => undefined)
      return pending
    },
  }
}
