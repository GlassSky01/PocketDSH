import { useEffect, useState } from 'react'
import type { Collaboration } from '../../services/chat/types.js'
import { callAndroid } from '../../services/android/bridge.js'
import { useTranslate } from '../../i18n/index.js'
import { Modal } from '../base/Modal.js'
import { Button } from '../base/Button.js'
import styles from './AgentPanel.module.css'

type Status = 'running' | 'completed' | 'failed' | 'interrupted'
type Turn = {
  id: string
  prompt: string
  answer?: string
  error?: string
  notices: string[]
  tools: { name: string; input: string; output: string; isError: boolean }[]
}
type Member = {
  id: string
  name: string
  parent: string
  description: string
  status: Status
  role: 'workflow' | 'subagent' | 'team'
  model: string
  readOnly: boolean
  turns?: Turn[]
}
type Task = {
  id: string
  status: 'pending' | 'in_progress' | 'completed'
  revision: number
  subject: string
  description: string
  ready: boolean
  blockedBy: string[]
  writeScopes: string[]
  writeScopeWarnings: string[]
  owner?: string
}
type Panel = {
  active: boolean
  agents: Member[]
  tasks: Task[]
  workflows: {
    id: string
    name: string
    description: string
    status: Status
    logs: string[]
    error?: string
    result?: string
    agentsStarted: number
  }[]
}

export const AgentIcon = () => (
  <svg
    width="17"
    height="17"
    viewBox="0 0 20 20"
    fill="none"
    stroke="currentColor"
    strokeWidth="1.45"
    strokeLinecap="round"
    strokeLinejoin="round"
    aria-hidden="true"
  >
    <circle cx="7.4" cy="6.2" r="3.1" />
    <path d="M1.8 16.6v-1.2c0-2.4 2.3-4 5.6-4s5.5 1.6 5.5 4v1.2M13.1 3.3a3 3 0 0 1 .1 5.9m1.7 2.6c2.3.6 3.3 2 3.3 4.5" />
  </svg>
)
const states = {
  running: 'collabActive',
  interrupted: 'collabStopped',
  completed: 'collabDone',
  failed: 'collabFailed',
} as const

export function AgentPanel({
  session,
  workspace,
  settings,
  busy,
  change,
  onClose,
}: {
  session: string | null
  workspace?: string
  settings?: Collaboration
  busy: boolean
  change: (value: Collaboration | undefined) => void
  onClose: () => void
}) {
  const t = useTranslate()
  const [data, setData] = useState<Panel>()
  const [name, select] = useState('')
  const [message, setMessage] = useState('')
  const [failure, setFailure] = useState(false)
  const [pending, setPending] = useState(false)
  const [confirming, setConfirming] = useState(false)
  const [stopping, setStopping] = useState('')
  const [version, refresh] = useState(0)
  useEffect(() => {
    if (!session) {
      return
    }
    let stopped = false
    let timer: number | undefined
    async function read() {
      try {
        const next = await callAndroid<Panel>('agents.snapshot', { session, workspace, name })
        if (!stopped) {
          setData(next)
        }
      } catch {
        if (!stopped) {
          setFailure(true)
        }
      } finally {
        if (!stopped && busy) {
          timer = window.setTimeout(read, 1300)
        }
      }
    }
    void read()
    return () => {
      stopped = true
      window.clearTimeout(timer)
    }
  }, [session, workspace, name, busy, version])
  const action = async (
    method: 'agents.interrupt' | 'agents.send' | 'agents.stopWorkflow',
    target = name
  ) => {
    setFailure(false)
    setPending(true)
    try {
      const result = await callAndroid(method, {
        session,
        workspace,
        name: target,
        message: message.trim(),
      })
      if (!result) {
        setFailure(true)
      } else if (method === 'agents.send') {
        setMessage('')
      }
      refresh((previous) => previous + 1)
    } catch {
      setFailure(true)
    } finally {
      setConfirming(false)
      setStopping('')
      setPending(false)
    }
  }
  const member = data?.agents.find((row) => row.name === name)
  const modes = [
    ['off', 'collabSingle'],
    ['agents', 'collabAgents'],
    ['team', 'collabTeam'],
  ] as const
  return (
    <Modal title={t('collaboration')} onClose={onClose} closable>
      <div className={styles.panel}>
        <div className={styles.modes}>
          {modes.map(([mode, label]) => (
            <button
              key={mode}
              type="button"
              disabled={busy}
              aria-pressed={(settings?.mode ?? 'off') === mode}
              onClick={() =>
                change(mode === 'off' ? undefined : { limit: 3, depth: 1, ...settings, mode })
              }
            >
              {t(label)}
            </button>
          ))}
        </div>
        <small>{t('collabHint')}</small>
        {settings && (
          <div className={styles.fields}>
            {(['limit', 'depth'] as const).map((field) => (
              <label key={field}>
                {t(field === 'limit' ? 'collabLimit' : 'collabDepth')}
                <select
                  value={settings[field]}
                  disabled={busy}
                  onChange={(event) => change({ ...settings, [field]: Number(event.target.value) })}
                >
                  {(field === 'limit' ? [1, 2, 3, 4, 5, 6, 7, 8] : [1, 2, 3]).map((n) => (
                    <option key={n}>{n}</option>
                  ))}
                </select>
              </label>
            ))}
          </div>
        )}
        {failure && <small role="alert">{t('collabError')}</small>}
        {settings &&
          data &&
          !data.workflows.length &&
          !data.agents.length &&
          !data.tasks.length && <p>{t('collabEmpty')}</p>}
        {!!data?.tasks.length && (
          <section>
            <strong>
              {t('collabBoard')} · {data.tasks.filter((task) => task.status === 'completed').length}
              /{data.tasks.length}
            </strong>
            {data.tasks.map((task) => (
              <details key={task.id}>
                <summary>
                  {task.subject} ·{' '}
                  <small>
                    {t(
                      task.status === 'completed'
                        ? 'collabDone'
                        : task.status === 'in_progress'
                          ? 'collabActive'
                          : task.ready
                            ? 'collabPending'
                            : 'collabBlocked'
                    )}
                  </small>
                </summary>
                <small>
                  {task.id} · v{task.revision}{' '}
                  {task.owner && ' · ' + t('collabOwner') + ' ' + task.owner}
                </small>
                <p>{task.description}</p>
                {!!task.blockedBy.length && (
                  <small>
                    {t('collabWaiting')} {task.blockedBy.join(', ')}
                  </small>
                )}
                {!!task.writeScopes.length && <pre>{task.writeScopes.join('\n')}</pre>}
                {!!task.writeScopeWarnings.length && <strong>{t('collabOverlap')}</strong>}
              </details>
            ))}
          </section>
        )}
        {!!data?.workflows.length && (
          <section>
            <strong>{t('collabWorkflow')}</strong>
            {data.workflows.map((run) => (
              <details key={run.id}>
                <summary>
                  {run.name} · {t(states[run.status])}
                </summary>
                <small>
                  {run.description} · {t('collabTasks')} {run.agentsStarted}
                </small>
                {!!run.logs.length && <pre>{run.logs.join('\n')}</pre>}
                {run.result && <pre>{run.result}</pre>}
                {run.error && <p>{run.error}</p>}
                {data.active && run.status === 'running' && (
                  <Button
                    size="s"
                    variant="dangerOutlined"
                    disabled={pending}
                    onClick={() => {
                      if (stopping === run.id) {
                        void action('agents.stopWorkflow', run.id)
                      } else {
                        setStopping(run.id)
                      }
                    }}
                  >
                    {t(stopping === run.id ? 'collabStopConfirm' : 'collabStop')}
                  </Button>
                )}
              </details>
            ))}
          </section>
        )}
        {!!data?.agents.length && (
          <section>
            <strong>
              {t('collabTasks')} · {data.agents.length}
            </strong>
            {data.agents.map((row) => (
              <div key={row.id} className={styles.member}>
                <button
                  className={styles.open}
                  type="button"
                  aria-expanded={name === row.name}
                  onClick={() => {
                    select(name === row.name ? '' : row.name)
                    setMessage('')
                    setConfirming(false)
                    setFailure(false)
                  }}
                >
                  <span>
                    {row.name} · {t(states[row.status])}
                  </span>
                  <small>{row.description}</small>
                </button>
                {member === row && (
                  <>
                    <small>
                      {member.model}
                      {member.readOnly && ' · ' + t('collabReadOnly')}
                    </small>
                    {member.turns?.map((turn, i) => (
                      <div className={styles.turn} key={turn.id}>
                        <strong>
                          {t('collabTurn')} {i + 1}
                        </strong>
                        <p>{turn.prompt}</p>
                        {turn.notices.map((text, index) => (
                          <p key={index}>{text}</p>
                        ))}
                        {turn.tools.map((tool, index) => (
                          <details key={index}>
                            <summary>
                              {tool.name}
                              {tool.isError && ' · ' + t('collabFailed')}
                            </summary>
                            <pre>{tool.input + '\n' + tool.output}</pre>
                          </details>
                        ))}
                        {turn.answer && <p>{turn.answer}</p>}
                        {turn.error && <small>{turn.error}</small>}
                      </div>
                    ))}
                    {data.active && member.role !== 'workflow' ? (
                      <form
                        onSubmit={(event) => {
                          event.preventDefault()
                          if (!pending && message.trim()) {
                            void action('agents.send')
                          }
                        }}
                      >
                        <textarea
                          value={message}
                          rows={2}
                          maxLength={16384}
                          onChange={(event) => setMessage(event.target.value)}
                          placeholder={t('collabSteer')}
                          aria-label={t('collabSteer')}
                        />
                        <div className={styles.fields}>
                          {member.status === 'running' && (
                            <Button
                              variant="dangerOutlined"
                              disabled={pending}
                              onClick={(event) => {
                                event.preventDefault()
                                if (confirming) {
                                  void action('agents.interrupt')
                                } else {
                                  setConfirming(true)
                                }
                              }}
                            >
                              {t(confirming ? 'collabStopConfirm' : 'collabStop')}
                            </Button>
                          )}
                          <Button type="submit" disabled={!message.trim() || pending}>
                            {t('collabSend')}
                          </Button>
                        </div>
                      </form>
                    ) : (
                      member.role !== 'workflow' && <small>{t('collabOffline')}</small>
                    )}
                  </>
                )}
              </div>
            ))}
          </section>
        )}
      </div>
    </Modal>
  )
}
