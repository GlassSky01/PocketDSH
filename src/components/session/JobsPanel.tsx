import { useEffect, useRef, useState } from 'react'
import { useTranslate } from '../../i18n/index.js'
import { callAndroid } from '../../services/android/bridge.js'
import { useJobs, type Job } from '../../services/android/jobs.js'
import { IconChevronDownOutline14, IconStopFill16 } from '../base/icons.js'
import { CopyButton } from '../messages/CopyButton.js'
import styles from './JobsPanel.module.css'

type Output = { command: string; output: string; gap: boolean; revision: number }
const labels = { running: 'jobRunning', stopping: 'jobStopping', completed: 'jobCompleted',
  killed: 'jobKilled', failed: 'jobFailed' } as const
const icons = { running: '●', stopping: '◌', completed: '✓', failed: '!', killed: '⊘' }
const elapsed = (job: Job) => {
  const seconds = Math.max(0, Math.floor(((job.finishedAt ?? Date.now()) - job.startedAt) / 1000))
  return Math.floor(seconds / 60) + ':' + String(seconds % 60).padStart(2, '0')
}

function JobOutput({ job }: { job: Job }) {
  const t = useTranslate()
  const [view, setView] = useState<Output>()
  const [failed, setFailed] = useState(false)
  const tail = useRef(true)
  const log = useRef<HTMLPreElement>(null)
  const { id, session, revision } = job
  useEffect(() => {
    let active = true
    void callAndroid<Output>('jobs.inspect', { session, job_id: id }).then((next) => {
      if (active) {setView(next); setFailed(false)}
    }).catch(() => {if (active) {setFailed(true)}})
    return () => {active = false}
  }, [session, id, revision])
  useEffect(() => {
    if (log.current && tail.current) {log.current.scrollTop = log.current.scrollHeight}
  }, [view])
  return (
    <div className={styles.terminal}>
      <div className={styles.command}>
        <code>$ {view?.command ?? job.label}</code>
        {view && <CopyButton text={view.command} />}
      </div>
      {view?.gap && <small>{t('jobGap')}</small>}
      {failed && <small role="alert">{t('jobError')}</small>}
      {view?.output && <pre ref={log} onScroll={(event) => {
        const node = event.currentTarget
        tail.current = node.scrollHeight - node.scrollTop - node.clientHeight < 24
      }}>{view.output}</pre>}
    </div>
  )
}

export function JobsPanel({ session }: { session: string }) {
  const t = useTranslate()
  const rows = useJobs((state) => state.rows).filter((row) => row.session === session)
  const [open, setOpen] = useState(false)
  const [all, setAll] = useState(false)
  const [expanded, setExpanded] = useState('')
  const [armed, setArmed] = useState('')
  const [error, setError] = useState(false)
  useEffect(() => {
    if (!armed) {return}
    const timer = window.setTimeout(() => setArmed(''), 4000)
    return () => window.clearTimeout(timer)
  }, [armed])
  if (!rows.length) {return null}
  const running = rows.filter((row) => !row.finishedAt).sort((a, b) => b.startedAt - a.startedAt)
  const finished = rows.filter((row) => row.finishedAt).sort((a, b) => (b.finishedAt ?? 0) - (a.finishedAt ?? 0))
  const collapse = rows.length > 10 && !all
  const visible = collapse ? running.slice(0, 4) : [...running, ...finished]
  return (
    <section className={styles.panel}>
      <button className={styles.header} aria-expanded={open} onClick={() => {setOpen(!open); setArmed('')}}>
        <code aria-hidden="true">&gt;_</code> {t('jobTitle')} · {running.length ? t('jobRunning') + ' ' + running.length : finished.length}
        <IconChevronDownOutline14 />
      </button>
      {open && <div className={styles.list}>
        {visible.map((job) => {
          const observable = !job.finishedAt || job.revision > 0
          const active = observable && expanded === job.id
          return (
            <div key={job.id}>
              <div className={styles.row}>
                <button disabled={!observable} aria-expanded={observable ? active : undefined}
                  className={styles.info} onClick={() => setExpanded(active ? '' : job.id)}>
                  <span data-state={job.status} aria-label={t(labels[job.status])}>{icons[job.status]}</span>
                  <code>{job.label}</code>
                  <small>{elapsed(job)}</small>
                  {observable && <IconChevronDownOutline14 />}
                </button>
                {job.status === 'running' && <button aria-label={t('jobKill')} className={styles.stop}
                  onBlur={() => setArmed('')} onClick={() => {
                    if (armed !== job.id) {setArmed(job.id); return}
                    setArmed('')
                    setError(false)
                    void callAndroid('jobs.stop', { session, job_id: job.id }).catch(() => setError(true))
                  }}>{armed === job.id ? t('jobConfirm') : <IconStopFill16 />}</button>}
              </div>
              {(active || !observable) && job.detail && <small>{t(labels[job.status])} · {job.detail}</small>}
              {active && <JobOutput job={job} />}
            </div>
          )
        })}
        {error && <small role="alert">{t('jobError')}</small>}
        {rows.length > 10 && <button onClick={() => setAll(!all)}>
          {collapse ? t('jobMore') + ' (' + (rows.length - visible.length) + ')' : t('jobLess')}
        </button>}
      </div>}
    </section>
  )
}
