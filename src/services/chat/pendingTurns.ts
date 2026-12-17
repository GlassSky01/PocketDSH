export type PendingTurn = {
  id: string
  session: string
  workspace: string
  source: string
  createdAt: number
  origin: 'relay' | 'schedule'
  content: string
}

/** Read the durable inbox on demand. Coalesce UI events while keeping delivery
 * ordered per session. An unacknowledged turn can be retried after restart. */
export function createInbox(
  list: () => Promise<PendingTurn[]>,
  accept: (entry: PendingTurn) => Promise<boolean>,
  ack: (id: string) => Promise<unknown>,
) {
  let running: Promise<void> | undefined
  let repeat = false
  async function drain() {
    do {
      repeat = false
      const busy = new Set<string>()
      for (const item of await list()) {
        if (busy.has(item.session)) {continue}
        if (await accept(item)) {await ack(item.id)}
        else {busy.add(item.session)}
      }
    } while (repeat)
  }
  return () => {
    if (running) {repeat = true; return running}
    running = drain().finally(() => {running = undefined})
    return running
  }
}
