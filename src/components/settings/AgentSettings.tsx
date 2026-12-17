import { PluginSettings } from './PluginSettings.js'
import { GlobalHomeSettings } from './GlobalHome.js'
import { useEffect, useState } from 'react'
import { useTranslate } from '../../i18n/index.js'
import { callAndroid, isAndroidApp } from '../../services/android/bridge.js'
import { getMcpToken, maxMcpServers,
  saveShell, saveSessionAccess, saveScheduleAccess, saveJobWake, saveAutoResume, removeMcpServer, saveInstructionDirectory, saveMcpServer, saveTimeContext,
  useAgentSettings, type McpServer } from '../../services/agentSettings.js'
import { useWorkspaceSettings } from '../../services/workspaceSettings.js'
import { resolveTimeZone } from '../../services/chat/timeContext.js'
import { showToast } from '../base/toastState.js'
import styles from './ModelsSettings.module.css'

export const AgentSettings = () => {
  const t = useTranslate()
  const { servers, autoResume, shell, jobWake, sessionAccess, scheduleAccess } = useAgentSettings()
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
          <label className={styles.presetChoice}>
            <input type="checkbox" checked={sessionAccess} onChange={(event) => {
              void saveSessionAccess(event.target.checked).catch(() => showToast({ type: 'error', key: 'agentSaveFailed' }))
            }} />
            {t('sessionAccess')}
          </label>
          <small>{t('sessionAccessHint')}</small>
          <label className={styles.presetChoice}>
            <input type="checkbox" checked={scheduleAccess} onChange={(event) => {
              try {saveScheduleAccess(event.target.checked)} catch {showToast({ type: 'error', key: 'agentSaveFailed' })}
            }} />
            {t('scheduleAccess')}
          </label>
          <small>{t('scheduleAccessHint')}</small>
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
          <PluginSettings />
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
                    <small>{server.transport === 'stdio' ? 'stdio' : 'HTTPS'} · {status[server.id]?.state === 'connected'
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
  const [transport, setTransport] = useState(server?.transport ?? 'http')
  const [url, setUrl] = useState(server?.transport === 'stdio' ? '' : server?.url ?? '')
  const [token, setToken] = useState(server && server.transport !== 'stdio' ? getMcpToken(server.id) : '')
  const [command, setCommand] = useState(server?.transport === 'stdio' ? server.command : '')
  const [args, setArgs] = useState<string[]>(server?.transport === 'stdio' ? server.args : [])
  const [trusted, setTrusted] = useState(server?.transport === 'stdio' && server.trusted)
  const updateArgs = (value: string[]) => {setArgs(value); setTrusted(false)}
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
        const identity = { name, workspace: scope || undefined }
        const config = transport === 'stdio' ? { ...identity, transport, command, args, trusted }
          : { ...identity, transport, url }
        if (await saveMcpServer(config, token.trim(), server?.id)) {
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
        <span>{t('agentMcpTransport')}</span>
        <select value={transport} onChange={(event) => {
          setTransport(event.target.value === 'stdio' ? 'stdio' : 'http')
          setToken('')
          setTrusted(false)
          setInvalid(false)
        }}>
          <option value="http">Streamable HTTP (HTTPS)</option>
          <option value="stdio">{t('agentMcpLocal')}</option>
        </select>
      </label>
      {transport === 'stdio' ? <>
        <label className={styles.field}>
          <span>{t('agentMcpProgram')}</span>
          <input value={command} maxLength={4096} required autoComplete="off" spellCheck={false}
            placeholder="/system/bin/…" onChange={(event) => {
              setCommand(event.target.value)
              setTrusted(false)
            }} />
        </label>
        {args.map((arg, index) => (
          <div key={index} className={styles.rowHead}>
            <label className={styles.field}>
              <span>{t('agentMcpArg')} {index + 1}</span>
              <input value={arg} maxLength={16384} autoComplete="off" spellCheck={false} onChange={(event) =>
                updateArgs(args.map((v, i) => i === index ? event.target.value : v))} />
            </label>
            <button type="button" className={styles.dangerButton}
              onClick={() => updateArgs(args.filter((_, i) => i !== index))}>{t('delete')}</button>
          </div>
        ))}
        <button type="button" className={styles.secondaryButton} onClick={() => updateArgs([...args, ''])}
          disabled={args.length >= 64}>{t('agentMcpAddArg')}</button>
        <label className={styles.presetChoice}>
          <input type="checkbox" required checked={trusted} onChange={(event) => setTrusted(event.target.checked)} />
          {t('agentMcpTrust')}
        </label>
      </> : <>
        <label className={styles.field}>
          <span>{t('agentMcpUrl')}</span>
          <input type="url" value={url} onChange={(event) => {
            const value = event.target.value
            setUrl(value)
            if (server && server.transport !== 'stdio' && token === getMcpToken(server.id)) {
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
      </>}
      <label className={styles.field}>
        <span>{t('agentMcpScope')}</span>
        <select value={scope} onChange={(event) => {
          setScope(event.target.value)
          setTrusted(false)
        }}>
          <option value="">{t('agentAllWorkspaces')}</option>
          {workspaces.map(({ id, name }) => <option key={id} value={id}>{name || id}</option>)}
          {scope && !workspaces.some(({ id }) => id === scope)
            ? <option value={scope}>{t('agentMissingWorkspace')}</option> : null}
        </select>
      </label>
      {invalid ? <span role="alert">{t(transport === 'stdio' ? 'agentInvalidStdio' : 'agentInvalidMcp')}</span> : null}
      <div className={styles.rowActions}>
        <button type="submit" className={styles.primaryButton} disabled={saving}>{t('presetSave')}</button>
        <button type="button" className={styles.secondaryButton} onClick={onClose} disabled={saving}>{t('cancel')}</button>
      </div>
    </form>
  )
}
