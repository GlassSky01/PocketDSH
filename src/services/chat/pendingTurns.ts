export type PendingTurn = {
  id: string
  session: string
  workspace: string
  source: string
  createdAt: number
  origin: 'relay' | 'schedule'
  targetKind?: 'session' | 'new_once' | 'new'
  title?: string
  owner?: string
  scheduledAt?: string
  modelSelection?: import('../modelSettings.js').ModelSelection
  presetId?: string
  filePolicy?: 'read-only' | 'ask'
  content: string
}

/** Coalesce notifications. Only a failed session waits for its retry. An
 * accepted turn whose acknowledgement failed can retry just the ack. After
 * process death the persisted message id is the deduplication key. */
export function createInbox(
  list: () => Promise<PendingTurn[]>,
  accept: (entry: PendingTurn) => Promise<boolean | 'discard'>,
  ack: (id: string, delivered: boolean) => Promise<unknown>,
  schedule?: (delay?: number) => void,
  now: () => number = Date.now,
) {
  let running: Promise<void> | undefined
  let repeat = false
  let listDelay = 0
  const retries = new Map<string, { at: number; delay: number; delivered?: boolean }>()
  const backoff = (delay = 0) => Math.min(60000, Math.max(1000, delay * 2))
  async function drain() {
    const errors: unknown[] = []
    let next = Infinity
    do {
      next = Infinity
      repeat = false
      const busy = new Set<string>()
      let entries: PendingTurn[]
      try {
        entries = await list()
        listDelay = 0
      } catch (error) {
        listDelay = backoff(listDelay)
        schedule?.(listDelay)
        throw error
      }
      const pending = new Set(entries.map((item) => item.id))
      for (const id of retries.keys()) {
        if (!pending.has(id)) {retries.delete(id)}
      }
      for (const item of entries) {
        if (busy.has(item.session)) {continue}
        const retry = retries.get(item.id)
        if (schedule && retry && now() < retry.at) {
          next = Math.min(next, retry.at)
          busy.add(item.session)
          continue
        }
        let delivered = retry?.delivered
        try {
          if (delivered === undefined) {
            const outcome = await accept(item)
            if (!outcome) {
              retries.delete(item.id)
              busy.add(item.session)
              continue
            }
            delivered = outcome === true
          }
          await ack(item.id, delivered)
          retries.delete(item.id)
        } catch (error) {
          const delay = backoff(retry?.delay)
          const at = now() + delay
          next = Math.min(next, at)
          retries.set(item.id, { at, delay, delivered })
          busy.add(item.session)
          errors.push(error)
        }
      }
    } while (repeat)
    schedule?.(next === Infinity ? undefined : Math.max(0, next - now()))
    if (errors.length) {throw errors[0]}
  }
  return () => {
    if (running) {repeat = true; return running}
    running = drain().finally(() => {running = undefined})
    return running
  }
}
