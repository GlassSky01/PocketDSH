// Time sampling policy adapted from DeepSeek Harness dsh-v0.2.2-rc.5 (MIT).
import type { ContextInjection } from '../api/types.js'
import type { AssistantMessage, Message } from './types.js'

export type TimeContextOptions = { enabled: boolean; refreshIntervalMs: number; timeZone?: string }
export type RequestClock = {
  refreshIntervalMs: number
  timeZone?: string
  browserTimeZones: string[]
  turn: number
  firstStep: number
  lastMessageAt?: number
  lastInjectionAt?: number
  lastTurnInjectionAt?: number
}

export const defaultTimeContext: TimeContextOptions = { enabled: true, refreshIntervalMs: 600_000 }

export const resolveTimeZone = (timeZone?: string) =>
  new Intl.DateTimeFormat('en-US', { timeZone }).resolvedOptions().timeZone

export const readTimeContextOptions = (input: unknown): TimeContextOptions => {
  if (!input || typeof input !== 'object') {
    return defaultTimeContext
  }
  const setting = input as Partial<TimeContextOptions>
  const interval = setting.refreshIntervalMs
  let timeZone: string | undefined
  try {
    if (typeof setting.timeZone === 'string' && setting.timeZone.trim()) {
      timeZone = resolveTimeZone(setting.timeZone.trim())
    }
  } catch {
    // The system zone is the fallback for an obsolete saved zone.
  }
  return { enabled: setting.enabled !== false, timeZone,
    refreshIntervalMs: typeof interval === 'number' && Number.isSafeInteger(interval) && interval >= 0
      ? interval : defaultTimeContext.refreshIntervalMs }
}

export const requestClock = (
  options: TimeContextOptions, history: Message[], prefix?: AssistantMessage,
): RequestClock | undefined => {
  if (!options.enabled) {
    return undefined
  }
  const replies = [...history, ...(prefix ? [prefix] : [])]
    .filter((entry): entry is AssistantMessage => entry.role === 'assistant')
  const last = replies.at(-1)
  let lastInjectionAt: number | undefined
  for (let index = replies.length - 1; index >= 0; index--) {
    const sample = replies[index].contextInjections?.findLast(({ clockStep }) => clockStep)
    if (sample) {
      lastInjectionAt = sample.at
      break
    }
  }
  const lastTurnInjectionAt = prefix?.contextInjections?.findLast(({ clockStep }) => clockStep)?.at
  const browserZone = resolveTimeZone()
  return {
    refreshIntervalMs: options.refreshIntervalMs, timeZone: options.timeZone,
    browserTimeZones: [...new Set([...(prefix?.contextTimeZones ?? []), browserZone])],
    turn: history.filter(({ role }) => role === 'user').length + 1,
    firstStep: prefix ? (prefix.stepMetrics?.length ?? 1) + 1 : 1,
    lastMessageAt: last?.contextEventAt ?? last?.completedAt ?? last?.contextInjections?.at(-1)?.at ?? last?.createdAt,
    lastInjectionAt, lastTurnInjectionAt,
  }
}

const elapsed = (ms: number) => {
  const seconds = Math.floor(Math.max(0, ms) / 1000)
  const days = Math.floor(seconds / 86_400)
  const hours = Math.floor(seconds / 3_600) % 24
  const minutes = Math.floor(seconds / 60) % 60
  return [days ? `${days}d` : '', hours ? `${hours}h` : '', minutes ? `${minutes}m` : '', `${seconds % 60}s`]
    .filter(Boolean).join(' ')
}

export const sampleClock = (
  clock: RequestClock, step: number, now: number,
): Omit<ContextInjection, 'beforeBlock'> | undefined => {
  if (clock.lastInjectionAt !== undefined && now >= clock.lastInjectionAt &&
    now - clock.lastInjectionAt < clock.refreshIntervalMs) {
    return undefined
  }
  const zones = [...new Set(clock.browserTimeZones)].sort()
  const zone = zones.length === 1 ? zones[0] : clock.timeZone ?? resolveTimeZone()
  const formatter = new Intl.DateTimeFormat('en-US', {
    timeZone: zone, year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit',
    minute: '2-digit', second: '2-digit', hourCycle: 'h23', timeZoneName: 'longOffset',
  })
  const parts = Object.fromEntries(formatter.formatToParts(now).map(({ type, value }) => [type, value]))
  const offset = parts.timeZoneName.replace(/^GMT$/, 'GMT+00:00').slice(3)
  const stamp = `${parts.year}-${parts.month}-${parts.day}T${parts.hour}:${parts.minute}:${parts.second}${offset}[${zone}]`
  const policy = zones.length === 1
    ? `Browser time zone for this request: ${zone}. Interpret otherwise-unqualified dates and times in this zone.`
    : `Browser time zone for this request: ${zones.length ? `mixed ${JSON.stringify(zones)}` : 'unavailable'}. ` +
      'Ask the user to clarify otherwise-unqualified dates and times.'
  const previous = step === 1 ? clock.lastMessageAt : clock.lastTurnInjectionAt
  const text = `Time sampled while preparing turn ${clock.turn}, step ${step}: ${stamp}\n${policy}\n` +
    `Elapsed since the preceding ${step === 1 ? 'model-visible message' : 'step context'}: ` +
    (previous === undefined ? 'unavailable.' : `${elapsed(now - previous)}.`)
  return { id: crypto.randomUUID(), text, at: now, clockStep: step,
    source: { kind: 'time-context', form: 'snapshot', sections: [{ name: 'time-context', text }] } }
}
