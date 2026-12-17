import type { FilePolicy } from '../agentSettings.js'
import type { ModelSelection } from '../modelSettings.js'
import type { PendingTurn } from './pendingTurns.js'
import type { Session, SessionSummary } from './types.js'

export type ScheduleSettings = {
  modelSelection: ModelSelection
  presetId: string
  filePolicy: FilePolicy
}

export type ScheduleTarget = 'this_session' | 'new_once' | 'new'
export type ScheduledTask = {
  id: string
  title: string
  prompt: string
  rrule: string
  scheduledAt: string
  scheduledAtLocal: string
  lastDelivery?: { deliveredAt: string; targetSessionId: string }
  target: { kind: 'session' | 'new_once' | 'new'; sessionId?: string }
  status: 'active' | 'paused' | 'ended'
  updatedAt: string
}

export type ScheduleFrequency = 'once' | 'daily' | 'weekly' | 'monthly' | 'custom'

export function makeRule(at: string, frequency: ScheduleFrequency, zone: string, custom: string) {
  if (frequency === 'custom') {
    return custom.trim()
  }
  const wall = at.replace(/[-:]/g, '')
  if (!/^\d{8}T\d{4}$/.test(wall)) {
    return ''
  }
  const start =
    !zone || zone === 'UTC' ? 'DTSTART:' + wall + '00Z' : 'DTSTART;TZID=' + zone + ':' + wall + '00'
  return (
    start + '\nRRULE:FREQ=' + (frequency === 'once' ? 'DAILY;COUNT=1' : frequency.toUpperCase())
  )
}

// Some Android WebViews report fixed offsets such as +00:00 instead of
// UTC. An RFC TZID cannot contain that colon. Use the IANA fixed zone where
// one exists. Otherwise show and edit the instant in UTC from the start.
export function scheduleZone(name: string) {
  if (!name || /^(?:UTC|GMT|Etc\/(?:UTC|GMT)|[+-]00:00)$/.test(name)) {return 'UTC'}
  const offset = /^([+-])(\d\d):00$/.exec(name)
  if (offset && Number(offset[2]) <= (offset[1] === '+' ? 14 : 12)) {
    return 'Etc/GMT' + (offset[1] === '+' ? '-' : '+') + Number(offset[2])
  }
  return name.includes('/') && !name.includes(':') ? name : 'UTC'
}

export function editorRule(rule: string | undefined, zoneName: string, now: number) {
  const zone = scheduleZone(zoneName)
  const initial = new Intl.DateTimeFormat('sv-SE', {
    timeZone: zone,
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
    hourCycle: 'h23',
  }).formatToParts(now + 15 * 60_000)
  const pieces = Object.fromEntries(initial.map((part) => [part.type, part.value]))
  const fallback =
    pieces.year + '-' + pieces.month + '-' + pieces.day + 'T' + pieces.hour + ':' + pieces.minute
  const simple = rule?.match(
    /^DTSTART(?:;TZID=([^:]+))?:(\d{4})(\d{2})(\d{2})T(\d{2})(\d{2})00Z?\nRRULE:FREQ=(DAILY;COUNT=1|DAILY|WEEKLY|MONTHLY)$/
  )
  if (!simple) {
    return { at: fallback, zone, frequency: (rule ? 'custom' : 'once') as ScheduleFrequency }
  }
  const [, tz, year, month, day, hour, minute, freq] = simple
  return {
    at: year + '-' + month + '-' + day + 'T' + hour + ':' + minute,
    zone: tz || 'UTC',
    frequency: (freq === 'DAILY;COUNT=1' ? 'once' : freq.toLowerCase()) as ScheduleFrequency,
  }
}

/** Imported children and chats whose workspace was detached cannot receive
 * calendar messages. Never turn a detached workspace into the default one. */
export function calendarAvailable(
  session: SessionSummary | undefined, boundWorkspace: string | undefined, defaultWorkspace: string
) {
  return !!session && !session.relation && !session.archived &&
    (session.workspaceId ?? defaultWorkspace) === (boundWorkspace ?? defaultWorkspace)
}

export const matchesTarget = (delivery: PendingTurn, model: ModelSelection) =>
  delivery.modelSelection?.providerId === model.providerId &&
  delivery.modelSelection?.modelId === model.modelId

/** New targets use a reserved session id, including after process restart.
 * Never grant silent writes or copy an unrelated active session's settings. */
export function newScheduleSession(
  delivery: PendingTurn,
  defaultWorkspace: string,
  now: number
): Session | undefined {
  if (
    delivery.origin !== 'schedule' ||
    !delivery.modelSelection ||
    !delivery.title ||
    !['new_once', 'new'].includes(delivery.targetKind ?? '')
  ) {
    return
  }
  return {
    id: delivery.session,
    title: delivery.title,
    createdAt: now,
    updatedAt: now,
    messages: [],
    rootMessageId: null,
    workspaceId: delivery.workspace || defaultWorkspace,
    modelSelection: delivery.modelSelection,
    presetId: delivery.presetId,
    filePolicy: delivery.filePolicy === 'read-only' ? 'read-only' : 'ask',
  }
}
