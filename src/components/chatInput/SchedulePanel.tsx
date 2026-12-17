import { useEffect, useState } from 'react'
import { useTranslate } from '../../i18n/index.js'
import { callAndroid } from '../../services/android/bridge.js'
import { useAgentSettings } from '../../services/agentSettings.js'
import type { PendingTurn } from '../../services/chat/pendingTurns.js'
import {
  editorRule,
  makeRule,
  type ScheduledTask,
  type ScheduleFrequency,
  type ScheduleTarget,
  type ScheduleSettings,
} from '../../services/chat/schedules.js'
import { resolveTimeZone } from '../../services/chat/timeContext.js'
import type { PendingSnapshot } from '../../services/chat/store.js'
import { Button } from '../base/Button.js'
import { Modal } from '../base/Modal.js'
import styles from './SchedulePanel.module.css'

export const ScheduleIcon = () => (
  <svg
    width="17"
    height="17"
    viewBox="0 0 20 20"
    fill="none"
    stroke="currentColor"
    strokeWidth="1.4"
    strokeLinecap="round"
    strokeLinejoin="round"
    aria-hidden="true"
  >
    <rect x="2.5" y="3.5" width="15" height="14" rx="3" />
    <path d="M2.5 8h15M6 2v3M14 2v3M10 10.5v2.4l2 1.1" />
  </svg>
)

type Props = {
  session: string
  workspace?: string
  settings: ScheduleSettings
  onClose: () => void
}
type Request = 'schedule_list' | 'schedule_create' | 'schedule_edit'
type Change = Record<string, unknown>
const targets = {
  this_session: 'scheduleHere',
  new_once: 'scheduleSame',
  new: 'scheduleEach',
} as const
const frequencies = {
  once: 'scheduleOnce',
  daily: 'scheduleDaily',
  weekly: 'scheduleWeekly',
  monthly: 'scheduleMonthly',
  custom: 'scheduleCustom',
} as const
const states = {
  active: 'scheduleActive',
  paused: 'schedulePaused',
  ended: 'scheduleEnded',
} as const
const readable = (time: string) => time.replace('T', ' ').replace(':00+', '+').replace(':00-', '-')

function useScheduleActions({ session, workspace, settings }: Props) {
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<'scheduleFailed' | 'scheduleConflict'>()
  const [version, refresh] = useState(0)
  const run = async <T,>(action: () => Promise<T>, success: (value: T) => void) => {
    if (busy) {
      return
    }
    setBusy(true)
    setError(undefined)
    try {
      const value = await action()
      success(value)
    } catch (reason) {
      setError(
        reason instanceof Error && reason.message === 'schedule_conflict'
          ? 'scheduleConflict'
          : 'scheduleFailed'
      )
    } finally {
      setBusy(false)
    }
  }
  const request = async <T,>(method: Request, input: Change, preview = false) => {
    const result = await callAndroid<T & { code?: string }>('schedules.call', {
      session,
      workspace,
      settings,
      method,
      input,
      preview,
    })
    if (result.code) {
      throw Error(result.code)
    }
    return result
  }
  return { busy, error, setError, run, request, version, reload: () => refresh((n) => n + 1) }
}

function ScheduleEditor({
  props,
  task,
  close,
  actions,
}: {
  props: Props
  task?: ScheduledTask
  close: () => void
  actions: ReturnType<typeof useScheduleActions>
}) {
  const t = useTranslate()
  const [initial] = useState(() =>
    editorRule(
      task?.rrule,
      resolveTimeZone(useAgentSettings.getState().timeContext.timeZone),
      Date.now()
    )
  )
  const [title, setTitle] = useState(task?.title ?? '')
  const [prompt, setPrompt] = useState(task?.prompt ?? '')
  const [at, setAt] = useState(initial.at)
  const [frequency, setFrequency] = useState<ScheduleFrequency>(initial.frequency)
  const [custom, setCustom] = useState(task?.rrule ?? '')
  const [target, setTarget] = useState<ScheduleTarget | ''>(task ? '' : 'this_session')
  const [preview, setPreview] = useState<ScheduledTask>()
  const rule = makeRule(at, frequency, initial.zone, custom)
  const { busy, error, run, request } = actions
  const input: Change = task
    ? { id: task.id, action: 'update', expectedUpdatedAt: task.updatedAt }
    : {}
  if (title.trim() !== task?.title) {
    input.title = title.trim()
  }
  if (prompt !== task?.prompt) {
    input.prompt = prompt
  }
  if (rule !== task?.rrule) {
    input.rrule = rule
  }
  if (target) {
    input.target = target
  }
  const ready = title.trim() && prompt.trim() && rule && (!task || Object.keys(input).length > 3)
  const save = () =>
    void run(
      () => request<ScheduledTask>(task ? 'schedule_edit' : 'schedule_create', input, !preview),
      (value) => {
        if (preview) {
          actions.reload()
          close()
        } else {
          setPreview(value)
        }
      }
    )
  const back = () => {
    if (busy) {
      return
    }
    if (preview) {
      setPreview(undefined)
    } else {
      close()
    }
  }
  return (
    <Modal
      title={t(preview ? 'schedulePreview' : task ? 'scheduleEdit' : 'scheduleNew')}
      onClose={back}
      closable
      mainClassName={styles.scroll}
      footer={
        <>
          <Button variant="outlined" disabled={busy} onClick={back}>
            {t('cancel')}
          </Button>
          <Button disabled={!ready || busy} onClick={save}>
            {t(preview ? 'scheduleSave' : 'schedulePreview')}
          </Button>
        </>
      }
    >
      {preview ? (
        <article className={styles.preview}>
          <strong>{preview.title}</strong>
          <p>{preview.prompt}</p>
          <p>
            {t('scheduleTarget')} ·{' '}
            {t(
              preview.target.kind === 'session'
                ? preview.target.sessionId === props.session
                  ? 'scheduleHere'
                  : 'scheduleOther'
                : targets[preview.target.kind]
            )}
          </p>
          <p>
            {t(states[preview.status])} · {readable(preview.scheduledAtLocal)}
          </p>
          <pre>{preview.rrule}</pre>
          <small>{t('scheduleWarning')}</small>
        </article>
      ) : (
        <div className={styles.fields}>
          <label>
            {t('scheduleTitle')}
            <input value={title} maxLength={120} onChange={(e) => setTitle(e.target.value)} />
          </label>
          <label>
            {t('schedulePrompt')}
            <textarea
              value={prompt}
              maxLength={32768}
              rows={2}
              onChange={(e) => setPrompt(e.target.value)}
            />
          </label>
          <label>
            {t('scheduleRule')}
            <select
              value={frequency}
              onChange={(e) => {
                const next = e.target.value as ScheduleFrequency
                if (next === 'custom' && !custom) {
                  setCustom(rule)
                }
                setFrequency(next)
              }}
            >
              {Object.entries(frequencies).map(([key, label]) => (
                <option key={key} value={key}>
                  {t(label)}
                </option>
              ))}
            </select>
          </label>
          {frequency === 'custom' ? (
            <label>
              DTSTART / RRULE
              <textarea
                rows={4}
                value={custom}
                spellCheck={false}
                maxLength={8192}
                onChange={(e) => setCustom(e.target.value)}
              />
            </label>
          ) : (
            <label>
              {t('scheduleAt')} · {initial.zone}
              <input type="datetime-local" value={at} onChange={(e) => setAt(e.target.value)} />
            </label>
          )}
          <label>
            {t('scheduleTarget')}
            <select
              value={target}
              onChange={(e) => setTarget(e.target.value as ScheduleTarget | '')}
            >
              {task && <option value="">{t('scheduleKeep')}</option>}
              {Object.entries(targets).map(([key, label]) => (
                <option key={key} value={key}>
                  {t(label)}
                </option>
              ))}
            </select>
          </label>
        </div>
      )}
      {error && <p role="alert">{t(error)}</p>}
    </Modal>
  )
}

export function SchedulePanel(props: Props) {
  const { session, workspace, onClose } = props
  const t = useTranslate()
  const actions = useScheduleActions(props)
  const { busy, error, setError, run, request, version, reload } = actions
  const [rows, setRows] = useState<ScheduledTask[]>()
  const [pending, setPending] = useState<PendingTurn[]>([])
  const [editing, setEditing] = useState<ScheduledTask | 'new'>()
  const [confirming, setConfirming] = useState('')
  const [readError, setReadError] = useState(false)

  useEffect(() => {
    if (editing) {
      return
    }
    let closed = false
    let timer: number | undefined
    const read = async () => {
      try {
        const [page, inbox] = await Promise.all([
          callAndroid<{ items: ScheduledTask[] }>('schedules.call', {
            session,
            workspace,
            method: 'schedule_list',
            input: { limit: 128 },
          }),
          callAndroid<PendingSnapshot>('sessions.pending', {}),
        ])
        if (!closed) {
          setReadError(false)
          setRows(page.items)
          setPending(
            inbox.entries.filter(
              (e) => e.origin === 'schedule' && e.workspace === (workspace ?? '')
            )
          )
        }
      } catch {
        if (!closed) {
          setReadError(true)
        }
      } finally {
        if (!closed) {
          timer = window.setTimeout(read, 5000)
        }
      }
    }
    void read()
    return () => {
      closed = true
      window.clearTimeout(timer)
    }
  }, [editing, session, workspace, version])

  const update = (row: ScheduledTask, remove = false) => {
    if (remove && confirming !== row.id) {
      setConfirming(row.id)
      return
    }
    void run(
      () =>
        request('schedule_edit', {
          id: row.id,
          action: remove ? 'delete' : 'update',
          expectedUpdatedAt: row.updatedAt,
          active: remove ? undefined : row.status !== 'active',
        }),
      () => {
        setConfirming('')
        reload()
      }
    )
  }
  const discard = (id: string) => {
    if (confirming !== id) {
      setConfirming(id)
      return
    }
    void run(
      () => callAndroid('sessions.ack', { id, delivered: false }),
      () => {
        setConfirming('')
        reload()
      }
    )
  }
  const edit = (row?: ScheduledTask | 'new') => {
    setConfirming('')
    setError(undefined)
    setEditing(row)
  }

  if (editing) {
    return (
      <ScheduleEditor
        key={editing === 'new' ? 'new' : editing.id}
        props={props}
        task={editing === 'new' ? undefined : editing}
        actions={actions}
        close={() => edit()}
      />
    )
  }
  return (
    <Modal
      title={t('scheduledTasks')}
      onClose={onClose}
      closable
      mainClassName={styles.scroll}
      footer={
        <Button block disabled={busy} onClick={() => edit('new')}>
          + {t('scheduleNew')}
        </Button>
      }
    >
      <small>{t('scheduleWarning')}</small>
      {(readError || error) && (
        <div role="alert" className={styles.buttons}>
          <span>{t(error ?? 'scheduleFailed')}</span>
          <Button
            variant="outlined"
            size="s"
            onClick={() => {
              setError(undefined)
              reload()
            }}
          >
            {t('retry')}
          </Button>
        </div>
      )}
      {!!pending.length && (
        <section className={styles.pending}>
          <strong>
            {t('scheduleWaiting')} · {pending.length}
          </strong>
          <small>{t('scheduleBlocked')}</small>
          {pending.map((entry) => (
            <details key={entry.id} className={styles.item}>
              <summary>{entry.title}</summary>
              <p>{entry.content}</p>
              <small>
                {entry.modelSelection?.modelId} · {entry.scheduledAt}
              </small>
              <Button
                size="s"
                variant="dangerOutlined"
                disabled={busy}
                onClick={() => discard(entry.id)}
              >
                {t(confirming === entry.id ? 'scheduleConfirmDiscard' : 'scheduleDiscard')}
              </Button>
            </details>
          ))}
        </section>
      )}
      {rows && !rows.length && !pending.length && (
        <div className={styles.empty}>
          <ScheduleIcon />
          {t('scheduleNever')}
        </div>
      )}
      {rows?.map((row) => (
        <details key={row.id} className={styles.item}>
          <summary>
            <span className={styles.status} data-active={row.status === 'active'}>
              {t(states[row.status])}
            </span>
            <strong>{row.title}</strong>
            <small>{readable(row.scheduledAtLocal)}</small>
          </summary>
          <p>{row.prompt}</p>
          <pre>{row.rrule}</pre>
          <small>
            {t('scheduleTarget')} ·{' '}
            {t(
              row.target.kind === 'session'
                ? row.target.sessionId === session
                  ? 'scheduleHere'
                  : 'scheduleOther'
                : targets[row.target.kind]
            )}
          </small>
          {row.lastDelivery && (
            <small>
              {t('scheduleLast')} · {new Date(row.lastDelivery.deliveredAt).toLocaleString()}
            </small>
          )}
          <div className={styles.buttons}>
            <Button size="s" variant="outlined" disabled={busy} onClick={() => edit(row)}>
              {t('scheduleEdit')}
            </Button>
            {row.status !== 'ended' && (
              <Button size="s" variant="outlined" disabled={busy} onClick={() => update(row)}>
                {t(row.status === 'paused' ? 'scheduleResume' : 'schedulePause')}
              </Button>
            )}
            <Button
              size="s"
              variant="dangerOutlined"
              disabled={busy}
              onClick={() => update(row, true)}
            >
              {t(confirming === row.id ? 'scheduleConfirmDelete' : 'delete')}
            </Button>
          </div>
        </details>
      ))}
    </Modal>
  )
}
