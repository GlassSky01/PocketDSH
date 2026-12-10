import { useState, type ReactNode } from 'react'
import { createPortal } from 'react-dom'
import { useTranslate } from '../../i18n/index.js'
import type { MessageUsage } from '../../services/api/types.js'
import { forkSession, selectSession, useChatStore } from '../../services/chat/store.js'
import type { AssistantMessage } from '../../services/chat/types.js'
import { useSettings } from '../../services/settings.js'
import { stopReadAloud } from '../../services/speech/readAloud.js'
import { useAnchoredPosition, useDismiss } from '../base/anchored.js'
import { IconBranchOutline16, IconDatabaseOutline16 } from '../base/icons.js'
import { Tooltip } from '../base/Tooltip.js'
import { showToast } from '../base/toastState.js'
import styles from './ReplyToolbar.module.css'

// Adapted from the DeepSeek Harness turn tail and token usage panel. MIT license, see LICENSE.
const compactTokens = (value: number) => {
  if (value < 1_000) {
    return String(value)
  }
  const millions = value >= 1_000_000
  const scaled = value / (millions ? 1_000_000 : 1_000)
  return `${scaled >= 100 ? Math.round(scaled) : Math.round(scaled * 10) / 10}${millions ? 'M' : 'K'}`
}

const UsagePanel = ({ usage, model }: { usage: MessageUsage; model: AssistantMessage['model'] }) => {
  const t = useTranslate()
  const locale = useSettings((state) => state.locale)
  const [open, setOpen] = useState(false)
  const { anchorRef, floatingRef, position } = useAnchoredPosition<HTMLButtonElement, HTMLDivElement>(
    open, { side: 'top', offset: 8, maxHeight: 440 }
  )
  const close = () => setOpen(false)
  useDismiss(open, [anchorRef, floatingRef], close)

  const { input_tokens: input, output_tokens: output, cache_read_input_tokens: read,
    cache_creation_input_tokens: write } = usage
  const prompt = input + read + write
  const total = prompt + output
  const number = new Intl.NumberFormat(locale)
  const exact = (count: number) => t('processUsageCount', { count: number.format(count) })
  const cacheHit = new Intl.NumberFormat(locale, {
    style: 'percent',
    maximumFractionDigits: read < prompt && read / prompt >= 0.9995
      ? Math.ceil(Math.log10(prompt / (prompt - read))) - 1 : 1,
  })

  return (
    <>
      <button
        type="button"
        ref={anchorRef}
        className={styles.usage}
        aria-haspopup="dialog"
        aria-expanded={open}
        onClick={() => setOpen(!open)}
      >
        <IconDatabaseOutline16 />
        <span>{t('processUsageTrigger', { total: t('processUsageCount', { count: compactTokens(total) }) })}</span>
      </button>
      {open ? createPortal(
        <div
          ref={floatingRef}
          className={styles.panel}
          role="dialog"
          aria-label={t('processUsage')}
          style={position ?? { visibility: 'hidden' }}
        >
          <div className={styles.heading}>
            <span><IconDatabaseOutline16 />{t('processUsage')}</span>
            <span>{exact(total)}</span>
          </div>
          <dl className={styles.details}>
            {model ? <><dt>{t('processUsageModel')}</dt><dd>{model}</dd></> : null}
            {prompt > 0 ? <><dt>{t('processUsageCacheHit')}</dt><dd>{cacheHit.format(read / prompt)}</dd></> : null}
            <dt>{t('processUsageInput')}</dt><dd>{exact(input)}</dd>
            <dt>{t('processUsageCacheRead')}</dt><dd>{exact(read)}</dd>
            <dt>{t('processUsageCacheWrite')}</dt><dd>{exact(write)}</dd>
            <dt>{t('processUsageOutput')}</dt><dd>{exact(output)}</dd>
          </dl>
        </div>, document.body
      ) : null}
    </>
  )
}

const ReplyClock = ({ timestamp, now }: { timestamp: number; now: number }) => {
  const t = useTranslate()
  const date = new Date(timestamp)
  if (!Number.isFinite(date.getTime())) {
    return null
  }
  const today = new Date(now)
  const y = date.getFullYear()
  const m = date.getMonth() + 1
  const d = date.getDate()
  const sameYear = y === today.getFullYear()
  const sameDay = sameYear && m === today.getMonth() + 1 && d === today.getDate()
  const hhmm = [date.getHours(), date.getMinutes()].map((value) => String(value).padStart(2, '0')).join(':')
  const label = sameDay ? hhmm : `${t(sameYear ? 'replyClockDate' : 'replyClockFullDate', { y, m, d })} ${hhmm}`
  return <time className={styles.clock} dateTime={date.toISOString()}>{label}</time>
}

export const ReplyToolbar = ({ sessionId, message, now, isLast, canFork, showTurn, children }: {
  sessionId: string
  message: AssistantMessage
  now: number
  isLast: boolean
  canFork: boolean
  showTurn: boolean
  children: ReactNode
}) => {
  const t = useTranslate()
  const [forking, setForking] = useState(false)
  const branchLabel = t('replyBranch')
  const fork = async () => {
    setForking(true)
    try {
      const id = await forkSession(sessionId, (title) =>
        t('workspaceForkTitle', { title: title || t('untitledChat') }), message.id
      )
      if (!id) {
        showToast({ key: 'workspaceForkFailed', type: 'error' })
      } else if (useChatStore.getState().activeId === sessionId) {
        stopReadAloud()
        selectSession(id)
      }
    } catch {
      showToast({ key: 'workspaceForkFailed', type: 'error' })
    } finally {
      setForking(false)
    }
  }
  const timestamp = message.completedAt ?? (message.startedAt === undefined || message.durationMs === undefined
    ? message.createdAt : message.startedAt + message.durationMs)
  return (
    <div className={styles.bar} data-actions-reveal={isLast ? 'always' : 'hover'}>
      {children}
      {showTurn ? (
        <>
          <Tooltip content={t(!canFork ? 'replyBranchUnavailable' : forking ? 'workspaceForkPending' : 'replyBranch')} placement="bottom">
            <button
              type="button"
              className={styles.branch}
              aria-label={branchLabel}
              aria-disabled={!canFork || forking || undefined}
              onClick={canFork && !forking ? fork : undefined}
            >
              <IconBranchOutline16 />
            </button>
          </Tooltip>
          <div className={styles.info}>
            {message.usage ? <UsagePanel usage={message.usage} model={message.model} /> : null}
            <ReplyClock timestamp={timestamp} now={now} />
          </div>
        </>
      ) : null}
    </div>
  )
}
