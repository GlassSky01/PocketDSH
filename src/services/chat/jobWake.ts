import type { Message } from './types.js'

// Only wake the branch that launched the job, after a clean model turn.
// Count consecutive automatic requests from the last human message.
export function canWakeJob(history: Message[], reply: string) {
  const last = history.at(-1)
  if (last?.role !== 'assistant' || last.status !== 'done' || last.stopReason !== 'end_turn' || last.recovery) {return false}
  let wakes = 0
  for (let i = history.length - 2; i >= 0; i--) {
    const message = history[i]
    if (message.role !== 'user') {continue}
    if (!message.origin) {break}
    if (message.origin === 'recovery' || (message.origin === 'job' && ++wakes >= 4)) {return false}
  }
  return history.some((message) => message.role === 'assistant' && message.id === reply)
}
