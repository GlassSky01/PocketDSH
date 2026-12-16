import { GlobalHomeSettings } from './GlobalHome.js'
import { useEffect, useState } from 'react'
import { useTranslate } from '../../i18n/index.js'
import { callAndroid, isAndroidApp } from '../../services/android/bridge.js'
import { getMcpToken, maxMcpServers,
  saveShell, saveJobWake, saveAutoResume, saveFilePolicy, type FilePolicy, removeMcpServer, saveInstructionDirectory, saveMcpServer, saveTimeContext,
  useAgentSettings, type McpServer } from '../../services/agentSettings.js'
import { useWorkspaceSettings } from '../../services/workspaceSettings.js'
import { resolveTimeZone } from '../../services/chat/timeContext.js'
import { showToast } from '../base/toastState.js'
import styles from './ModelsSettings.module.css'

export const AgentSettings = () => {
  const t = useTranslate()
  const { servers, filePolicy, autoResume, shell, jobWake } = useAgentSettings()
  const [editor, setEditor] = useState<McpServer | 'new' | null>(null)
  const [status, setStatus] = useState<Record<string, { state: string; count: number }>>({})
  useEffect(() => {
    if (!isAndroidApp || !servers.length) {return}
    const refresh = () => void callAndroid<typeof status>('mcp.status', {}).then(setStatus).catch(() => {})
    refresh()
    const timer = window.setInterval(refresh, 3000)
    return () => window.clearInterval(timer)
  }, [servers])
  const [removing, setRemoving] = useState(false)
  const workspaces = useWorkspaceSettings((state) => state.custom)
  return (
    <section className={styles.section}>
      <TimeContextSettings />
      {isAndroidApp ? (
        <>
          <label className={styles.field}>
            <span>{t('agentFilePolicy')}</span>
            <select value={filePolicy} onChange={(event) => {
              try {
                saveFilePolicy(event.target.value as FilePolicy)
              } catch {
                showToast({ type: 'error', key: 'agentSaveFailed' })
              }
            }}>
              <option value="workspace-write">{t('agentFileWrite')}</option>
              <option value="ask">{t('agentFileAsk')}</option>
              <option value="request-write">{t('fileEscalate')}</option>
              <option value="read-only">{t('agentFileRead')}</option>
            </select>
            <small>{t('agentFileScope')}</small>
          </label>
          <label className={styles.presetChoice}>
            <input type="checkbox" checked={autoResume} onChange={(event) => {
              try {saveAutoResume(event.target.checked)} catch {showToast({ type: 'error', key: 'agentSaveFailed' })}
            }} />
            {t('autoRecovery')}
          </label>
          <label className={styles.presetChoice}>
            <input type="checkbox" checked={shell} onChange={(event) => {
              void saveShell(event.target.checked).catch(() => showToast({ type: 'error', key: 'agentSaveFailed' }))
            }} />
            {t('shellEnable')}
          </label>
          <small>{t('shellWarning')}</small>
          {shell && <label className={styles.presetChoice}>
            <input type="checkbox" checked={jobWake} onChange={(event) => {
              try {saveJobWake(event.target.checked)} catch {showToast({ type: 'error', key: 'agentSaveFailed' })}
            }} />
            {t('jobWake')}
          </label>}
          {shell && <button className={styles.secondaryButton} type="button" onClick={() => {
            void callAndroid('shell.reset', {}).then(() => showToast({ key: 'shellResetDone' }))
              .catch(() => showToast({ type: 'error', key: 'agentSaveFailed' }))
          }}>{t('shellReset')}</button>}
          <GlobalHomeSettings />
          <WorkspaceDirectorySettings />
          <header className={styles.sectionHeader}>
            <h2>{t('agentMcp')}</h2>
            <p>{t('agentMcpDescription')}</p>
          </header>
          <ul className={styles.rows}>
            {servers.map((server) => (
              <li className={styles.rowCard} key={server.id}>
                <div className={styles.rowHead}>
                  <div className={styles.rowIdentity}>
                    <strong>{server.name}</strong>
                    <small>{status[server.id]?.state === 'connected'
                      ? t('mcpConnected') + ' · ' + status[server.id].count
                      : t(!status[server.id] ? 'mcpIdle' : status[server.id].state === 'offline' ? 'mcpOffline'
                        : status[server.id].state === 'connecting' ? 'mcpConnecting' : 'mcpRetrying')}</small>
                    <span className={styles.rowTag}>{server.workspace
                      ? workspaces.find(({ id }) => id === server.workspace)?.name || t('agentMissingWorkspace')
                      : t('agentAllWorkspaces')}</span>
                  </div>
                  <div className={styles.rowActions}>
                    <button type="button" className={styles.secondaryButton} disabled={removing}
                      onClick={() => setEditor(server)}>{t('presetEdit')}</button>
                    <button type="button" className={styles.dangerButton} disabled={removing}
                      onClick={async () => {
                        setRemoving(true)
                        try {
                          await removeMcpServer(server.id)
                          if (typeof editor === 'object' && editor?.id === server.id) {
                            setEditor(null)
                          }
                        } catch {
                          showToast({ type: 'error', key: 'agentSaveFailed' })
                        } finally {
                          setRemoving(false)
                        }
                      }}>{t('delete')}</button>
                  </div>
                </div>
              </li>
            ))}
          </ul>
          {editor ? <McpEditor key={editor === 'new' ? editor : editor.id}
            server={editor === 'new' ? undefined : editor} onClose={() => setEditor(null)} />
            : <div className={styles.rowActions}>
              <button type="button" className={styles.secondaryButton} disabled={servers.length >= maxMcpServers || removing}
                onClick={() => setEditor('new')}>{t('agentAddMcp')}</button>
            </div>}
        </>
      ) : null}
    </section>
  )
}

const TimeContextSettings = () => {
  const t = useTranslate()
  const saved = useAgentSettings((state) => state.timeContext)
  const [enabled, setEnabled] = useState(saved.enabled)
  const [interval, setIntervalDraft] = useState(String(saved.refreshIntervalMs))
  const [zone, setZone] = useState(saved.timeZone ?? '')
  return (
    <form className={styles.editor} onSubmit={(event) => {
      event.preventDefault()
      try {
        const refreshIntervalMs = Number(interval)
        const timeZone = zone.trim() ? resolveTimeZone(zone.trim()) : undefined
        if (!interval || !Number.isSafeInteger(refreshIntervalMs) || refreshIntervalMs < 0) {
          throw new Error('Invalid refresh interval')
        }
        saveTimeContext({ enabled, refreshIntervalMs, timeZone })
        setZone(timeZone ?? '')
      } catch {
        showToast({ type: 'error', key: 'agentTimeContextInvalid' })
      }
    }}>
      <label className={styles.presetChoice}>
        <input type="checkbox" checked={enabled} onChange={(event) => setEnabled(event.target.checked)} />
        {t('agentTimeContext')}
      </label>
      <label className={styles.field}>
        <span>{t('agentTimeContextInterval')}</span>
        <input type="number" min={0} step={1} value={interval} required
          onChange={(event) => setIntervalDraft(event.target.value)} />
      </label>
      <label className={styles.field}>
        <span>{t('agentTimeContextZone')}</span>
        <input value={zone} maxLength={100} placeholder="Asia/Shanghai"
          onChange={(event) => setZone(event.target.value)} />
      </label>
      <div className={styles.rowActions}>
        <button type="submit" className={styles.primaryButton} disabled={
          saved.enabled === enabled && String(saved.refreshIntervalMs) === interval && (saved.timeZone ?? '') === zone
        }>{t('presetSave')}</button>
      </div>
    </form>
  )
}

const WorkspaceDirectorySettings = () => {
  const t = useTranslate()
  const workspaces = useWorkspaceSettings((state) => state.custom)
  const [workspace, setWorkspace] = useState(() => useWorkspaceSettings.getState().activeId)
  const selected = workspaces.find(({ id }) => id === workspace) ?? workspaces[0]
  return (
    <>
      {selected ? (
        <>
          <label className={styles.field}>
            <span>{t('agentMcpScope')}</span>
            <select value={selected.id} onChange={(event) => setWorkspace(event.target.value)}>
              {workspaces.map(({ id, name }) => <option key={id} value={id}>{name || id}</option>)}
            </select>
          </label>
          <InstructionDirectory key={selected.id} workspace={selected.id} />
        </>
      ) : null}
    </>
  )
}

const InstructionDirectory = ({ workspace }: { workspace: string }) => {
  const t = useTranslate()
  const saved = useAgentSettings((state) => state.instructionDirectories[workspace] ?? '.')
  const [path, setPath] = useState(saved)
  const [saving, setSaving] = useState(false)
  return (
    <form className={styles.editor} onSubmit={async (event) => {
      event.preventDefault()
      setSaving(true)
      try {
        if (await saveInstructionDirectory(workspace, path)) {
          setPath(path.trim() || '.')
        } else {
          showToast({ type: 'error', key: 'agentInstructionDirectoryInvalid' })
        }
      } catch {
        showToast({ type: 'error', key: 'agentSaveFailed' })
      } finally {
        setSaving(false)
      }
    }}>
      <label className={styles.field}>
        <span>{t('agentInstructionDirectory')}</span>
        <input value={path} maxLength={1024} disabled={saving} onChange={(event) => setPath(event.target.value)} />
      </label>
      <div className={styles.rowActions}>
        <button type="submit" className={styles.primaryButton} disabled={saving || (path.trim() || '.') === saved}>
          {t('presetSave')}
        </button>
      </div>
    </form>
  )
}

const McpEditor = ({ server, onClose }: { server?: McpServer; onClose: () => void }) => {
  const t = useTranslate()
  const workspaces = useWorkspaceSettings((state) => state.custom)
  const [name, setName] = useState(server?.name ?? '')
  const [url, setUrl] = useState(server?.url ?? '')
  const [token, setToken] = useState(server ? getMcpToken(server.id) : '')
  const [scope, setScope] = useState(server?.workspace ?? '')
  const [saving, setSaving] = useState(false)
  const [invalid, setInvalid] = useState(false)
  return (
    <form className={styles.rowCardOpen} onSubmit={async (event) => {
      event.preventDefault()
      if (saving) {
        return
      }
      setSaving(true)
      setInvalid(false)
      try {
        if (await saveMcpServer({ name, url, workspace: scope || undefined }, token.trim(), server?.id)) {
          onClose()
        } else {
          setInvalid(true)
        }
      } catch {
        showToast({ type: 'error', key: 'agentSaveFailed' })
      } finally {
        setSaving(false)
      }
    }}>
      <label className={styles.field}>
        <span>{t('agentMcpName')}</span>
        <input value={name} onChange={(event) => setName(event.target.value)} required maxLength={20} />
      </label>
      <label className={styles.field}>
        <span>{t('agentMcpUrl')}</span>
        <input type="url" value={url} onChange={(event) => {
          const value = event.target.value
          setUrl(value)
          if (server && token === getMcpToken(server.id)) {
            try {
              if (new URL(value).origin !== new URL(server.url).origin) {
                setToken('')
              }
            } catch {
              // A partially entered URL is not saved.
            }
          }
        }} required maxLength={2048} />
      </label>
      <label className={styles.field}>
        <span>{t('agentMcpToken')}</span>
        <input type="password" autoComplete="off" value={token} maxLength={4096}
          onChange={(event) => setToken(event.target.value)} />
      </label>
      <label className={styles.field}>
        <span>{t('agentMcpScope')}</span>
        <select value={scope} onChange={(event) => setScope(event.target.value)}>
          <option value="">{t('agentAllWorkspaces')}</option>
          {workspaces.map(({ id, name }) => <option key={id} value={id}>{name || id}</option>)}
          {scope && !workspaces.some(({ id }) => id === scope)
            ? <option value={scope}>{t('agentMissingWorkspace')}</option> : null}
        </select>
      </label>
      {invalid ? <span role="alert">{t('agentInvalidMcp')}</span> : null}
      <div className={styles.rowActions}>
        <button type="submit" className={styles.primaryButton} disabled={saving}>{t('presetSave')}</button>
        <button type="button" className={styles.secondaryButton} onClick={onClose} disabled={saving}>{t('cancel')}</button>
      </div>
    </form>
  )
}
