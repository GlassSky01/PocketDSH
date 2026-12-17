import { useState, type ReactNode } from 'react'
import { createPortal } from 'react-dom'
import { useTranslate } from '../../i18n/index.js'
import { getSessionContext, getSessionStats } from '../../services/chat/sessionStats.js'
import { compactTokens, promptTokens } from '../../services/chat/tokenUsage.js'
import type { Session } from '../../services/chat/types.js'
import { resolveModel, useModelSettings } from '../../services/modelSettings.js'
import { resolvePreset, usePresetSettings } from '../../services/presetSettings.js'
import { useSettings } from '../../services/settings.js'
import { useAnchoredPosition, useDismiss } from '../base/anchored.js'
import { IconDatabaseOutline16, IconGaugeOutline16 } from '../base/icons.js'
import panels from '../messages/ReplyToolbar.module.css'
import styles from './SessionStats.module.css'

type Detail = { label: string; value: string }

// Adapted from DeepSeek Harness StatsPills and ContextMeter. MIT license, see LICENSE.
const Stat = ({ icon, reading, note, ariaLabel, title, value, details, children }: {
  icon: ReactNode
  reading: string
  note?: string
  ariaLabel?: string
  title: string
  value?: string
  details?: Detail[]
  children?: ReactNode
}) => {
  const [open, setOpen] = useState(false)
  const interactive = Boolean(children || details?.length)
  const { anchorRef, floatingRef, position } = useAnchoredPosition<HTMLButtonElement, HTMLDivElement>(
    open && interactive, { side: 'top', offset: 8, maxHeight: 360 }
  )
  useDismiss(open && interactive, [anchorRef, floatingRef], () => setOpen(false))
  const label = ariaLabel ?? (note ? `${reading} · ${note}` : reading)
  const content = <>{icon}<span>{reading}{note ? <> · {note}</> : null}</span></>
  if (!interactive) {
    return <span className={styles.stat} title={label}>{content}</span>
  }
  return (
    <>
      <button
        type="button"
        ref={anchorRef}
        className={styles.stat}
        aria-label={label}
        aria-haspopup="dialog"
        aria-expanded={open}
        title={open ? undefined : label}
        onClick={() => setOpen(!open)}
      >
        {content}
      </button>
      {open ? createPortal(
        <div
          ref={floatingRef}
          className={panels.panel}
          role="dialog"
          aria-label={title}
          style={position ?? { visibility: 'hidden' }}
        >
          <div className={panels.heading}>
            <span>{icon}{title}</span>
            {value ? <span>{value}</span> : null}
          </div>
          {children}
          {details?.length ? (
            <dl className={panels.details}>
              {details.map(({ label, value }) => (
                <StatDetail key={label} label={label} value={value} />
              ))}
            </dl>
          ) : null}
        </div>, document.body
      ) : null}
    </>
  )
}

const StatDetail = ({ label, value, swatch }: Detail & { swatch?: string }) => (
  <><dt>{swatch ? <i className={`${styles.swatch} ${swatch}`} aria-hidden="true" /> : null}{label}</dt><dd>{value}</dd></>
)

const radius = 5.5
const circumference = 2 * Math.PI * radius
const ContextRing = ({ percent }: { percent: number }) => (
  <svg viewBox="0 0 14 14" width="14" height="14" aria-hidden="true" className={styles.ring}>
    <circle cx="7" cy="7" r={radius} opacity="0.28" />
    <circle cx="7" cy="7" r={radius}
      strokeDasharray={`${circumference * percent / 100} ${circumference}`}
      transform="rotate(-90 7 7)"
    />
  </svg>
)

export const SessionStats = ({ session }: { session: Session }) => {
  const t = useTranslate()
  const locale = useSettings((state) => state.locale)
  const models = useModelSettings()
  const system = usePresetSettings((state) => resolvePreset(session.presetId, state).prompt)
  const route = resolveModel(models, session.modelSelection)
  const stats = getSessionStats(session)
  const context = getSessionContext(session, system, route)
  const usage = stats.usage
  const input = usage ? promptTokens(usage) : 0
  const total = input + (usage?.output_tokens ?? 0)
  const read = usage?.cache_read_input_tokens ?? 0
  const number = new Intl.NumberFormat(locale)
  const exact = (count: number) => t('processUsageCount', { count: number.format(count) })
  const count = (tokens: number) => t('processUsageCount', { count: compactTokens(tokens) })
  const hitPercent = input ? new Intl.NumberFormat(locale, {
    style: 'percent',
    maximumFractionDigits: read < input && read / input >= 0.995
      ? Math.floor(Math.log10(input / (input - read) / 2)) - 1 : 0,
  }).format(read / input) : undefined
  const counts = t('sessionStatsCounts', { turns: stats.turns, steps: stats.steps })
  const duration = (value: number) => {
    if (value < 60_000) {
      return t('sessionStatsSeconds', { seconds: Math.round(value / 100) / 10 })
    }
    const seconds = Math.round(value / 1000)
    return t('sessionStatsMinutes', { minutes: Math.floor(seconds / 60), seconds: seconds % 60 })
  }
  const rate = stats.decodeTokens / (stats.decodeMs / 1_000)
  const speed = stats.decodeMs > 0
    ? t('sessionStatsSpeed', { rate: rate >= 10 ? Math.round(rate) : Math.round(rate * 10) / 10 })
    : undefined
  const timings: Detail[] = [
    ...(stats.llmMs > 0 ? [{ label: t('sessionStatsModelTime'), value: duration(stats.llmMs) }] : []),
    ...(stats.toolMs > 0 ? [{ label: t('sessionStatsToolTime'), value: duration(stats.toolMs) }] : []),
    ...(stats.ttftSteps > 0 ? [{ label: t('sessionStatsFirstToken'), value: duration(stats.ttftMs / stats.ttftSteps) }] : []),
    ...(speed ? [{ label: t('sessionStatsDecodeRate'), value: speed }] : []),
  ]
  const buckets: Detail[] = usage ? [
    ...(hitPercent ? [{ label: t('processUsageCacheHit'), value: hitPercent }] : []),
    { label: t('processUsageInput'), value: exact(usage.input_tokens) },
    { label: t('processUsageCacheRead'), value: exact(read) },
    ...(usage.cache_creation_input_tokens ? [{
      label: t('processUsageCacheWrite'), value: exact(usage.cache_creation_input_tokens),
    }] : []),
    { label: t('processUsageOutput'), value: exact(usage.output_tokens) },
  ] : []
  const contextLabels = [t('sessionStatsSystem'), t('sessionStatsToolDefinitions'), t('sessionStatsMessages')]
  const colors = [styles.system, styles.tools, styles.messages]
  const breakdownTotal = context?.breakdown.reduce((sum, value) => sum + value, 0) ?? 0
  return (
    <div className={styles.bar}>
      {stats.steps > 0 ? (
        <Stat icon={<IconGaugeOutline16 />} reading={counts} note={speed}
          title={t('sessionStatsActivity')} value={counts} details={timings} />
      ) : null}
      {total > 0 ? (
        <Stat icon={<IconDatabaseOutline16 />} reading={count(total)}
          note={hitPercent ? t('sessionStatsCache', { percent: hitPercent }) : undefined}
          title={t('sessionStatsUsage')} value={exact(total)} details={buckets} />
      ) : null}
      {context ? (
        <Stat icon={<ContextRing percent={context.percent} />} reading={`${context.percent}%`}
          ariaLabel={t('sessionStatsContextPercent', { percent: context.percent })}
          title={t('sessionStatsContextPercent', { percent: context.percent })}
          value={`~${compactTokens(context.used)} / ${compactTokens(context.capacity)}`}
        >
          <div className={styles.track} aria-hidden="true">
            {breakdownTotal > 0 ? context.breakdown.map((tokens, index) => tokens > 0 ? (
              <span key={colors[index]} className={colors[index]}
                style={{ width: `${context.percent * tokens / breakdownTotal}%` }} />
            ) : null) : <span className={styles.messages} style={{ width: `${context.percent}%` }} />}
          </div>
          <dl className={panels.details}>
            {context.breakdown.map((tokens, index) => (
              <StatDetail key={colors[index]}
                label={contextLabels[index]} value={`~${count(tokens)}`} swatch={colors[index]} />
            ))}
          </dl>
        </Stat>
      ) : null}
    </div>
  )
}
