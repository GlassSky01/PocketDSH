import { useState } from 'react'
import { useTranslate } from '../../i18n/index.js'
import { maxPlugins, maxPluginSize, parsePlugin, setPlugin, usePlugins,
  type InstalledPlugin } from '../../services/agentPlugins.js'
import { useWorkspaceSettings } from '../../services/workspaceSettings.js'
import { showToast } from '../base/toastState.js'
import styles from './ModelsSettings.module.css'

const example = JSON.stringify({
  version: 1, id: 'example', scopes: ['main', 'subagent'],
  runtime: 'Current agent {{name}}. Text checks in this run: {{state}}',
  tools: [{
    name: 'length', description: 'Count Unicode code points in a string.',
    inputSchema: { type: 'object', properties: { text: { type: 'string' } }, required: ['text'], additionalProperties: false },
    body: 'state.checks = (state.checks || 0) + 1; return Array.from(args.text).length',
  }],
}, null, 2)

export const PluginSettings = () => {
  const t = useTranslate()
  const {plugins} = usePlugins()
  const workspaces = useWorkspaceSettings((state) => state.custom)
  const [editing, setEditing] = useState<InstalledPlugin | 'new' | null>(null)
  const [draft, setDraft] = useState('')
  const [workspace, setWorkspace] = useState('')
  const [enabled, setEnabled] = useState(false)
  const [invalid, setInvalid] = useState(false)
  const edit = (entry?: InstalledPlugin) => {
    setEditing(entry ?? 'new')
    setDraft(entry ? JSON.stringify(entry.plugin, null, 2) : example)
    setEnabled(entry?.enabled === true)
    setWorkspace(entry?.workspace ?? '')
    setInvalid(false)
  }
  const change = (id: string | null, value?: InstalledPlugin) => {
    try {
      if (setPlugin(id,value)) {
        setEditing(null)
      } else {
        setInvalid(true)
      }
    } catch {
      showToast({key:'agentSaveFailed', type:'error'})
    }
  }
  return <>
    <header className={styles.sectionHeader}>
      <h2>{t('localPlugins')}</h2>
      <p>{t('localPluginDescription')}</p>
    </header>
    <ul className={styles.rows}>
      {plugins.map((item) => (
        <li className={styles.rowCard} key={item.plugin.id}>
          <div className={styles.rowIdentity}>
            <label className={styles.presetChoice}>
              <input type="checkbox" checked={item.enabled} disabled={!!editing}
                onChange={(event) => change(item.plugin.id, {...item,enabled:event.target.checked})} />
              <strong>{item.plugin.id}</strong>
            </label>
            <small>{item.plugin.scopes.join(' · ')}</small>
            <span className={styles.rowTag}>{item.workspace ?
              workspaces.find(({id}) => id === item.workspace)?.name || t('agentMissingWorkspace') : t('agentAllWorkspaces')}</span>
          </div>
          <div className={styles.rowActions}>
            <button type="button" className={styles.secondaryButton} disabled={!!editing}
              onClick={() => edit(item)}>{t('presetEdit')}</button>
            <button type="button" className={styles.dangerButton} disabled={!!editing}
              onClick={() => change(item.plugin.id)}>{t('delete')}</button>
          </div>
        </li>
      ))}
    </ul>
    {editing ? <form className={styles.editor} onSubmit={(event) => {
      event.preventDefault()
      const plugin = parsePlugin(draft)
      if (!plugin) {setInvalid(true);return}
      change(editing === 'new' ? null : editing.plugin.id, { plugin, enabled, workspace: workspace || undefined })
    }}>
      <label className={styles.field}>
        <span>{t('agentMcpScope')}</span>
        <select value={workspace} onChange={(event) => setWorkspace(event.target.value)}>
          <option value="">{t('agentAllWorkspaces')}</option>
          {workspaces.map(({id,name}) => <option value={id} key={id}>{name || id}</option>)}
          {workspace && !workspaces.some(({id}) => id === workspace)
            ? <option value={workspace}>{t('agentMissingWorkspace')}</option> : null}
        </select>
      </label>
      <label className={styles.field}>
        <span>{t('localPluginJson')}</span>
        <textarea value={draft} spellCheck={false} rows={12} required maxLength={maxPluginSize}
          onChange={(event) => {setInvalid(false); setDraft(event.target.value)}} />
      </label>
      <label className={styles.presetChoice}>
        <input type="checkbox" checked={enabled} onChange={(event) => setEnabled(event.target.checked)} />
        {t('localPluginEnable')}
      </label>
      {invalid ? <span role="alert">{t('localPluginInvalid')}</span> : null}
      <div className={styles.rowActions}>
        <button type="submit" className={styles.primaryButton}>{t('presetSave')}</button>
        <button type="button" className={styles.secondaryButton} onClick={() => setEditing(null)}>{t('cancel')}</button>
      </div>
    </form> : <div className={styles.rowActions}>
      <button type="button" className={styles.secondaryButton} disabled={plugins.length >= maxPlugins}
        onClick={() => edit()}>{t('localPluginAdd')}</button>
    </div>}
  </>
}
