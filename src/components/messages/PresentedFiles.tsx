import { useState } from 'react'
import { useTranslate } from '../../i18n/index.js'
import { callAndroid, isAndroidApp } from '../../services/android/bridge.js'
import type { PresentedFile, RecordedTool } from '../../services/api/types.js'
import { FileIcon } from '../files/FileIcon.js'
import styles from './PresentedFiles.module.css'

export function PresentedFiles({ workspaceId, tools }: { workspaceId?: string; tools: RecordedTool[] }) {
  const t = useTranslate()
  const [error, setError] = useState(false)
  const files = new Map<string, PresentedFile>()
  for (const tool of tools) {
    if (tool.name === 'present' && !tool.isError) {
      for (const file of tool.presented ?? []) {files.set(file.path, file)}
    }
  }
  if (!files.size) {return null}
  return (
    <section className={styles.list} aria-label={t('processPresent')}>
      {[...files.values()].map(({ path, description, binding }) => (
        <button type="button" key={path} disabled={!isAndroidApp} onClick={() => {
          setError(false)
          void callAndroid('workspace.openDelivery', { workspaceId, path, binding }).catch(() => setError(true))
        }}>
          <FileIcon ext={path.split('.').at(-1)?.toUpperCase() ?? ''} />
          <span><strong>{path}</strong>{description && <small>{description}</small>}</span>
          {isAndroidApp && <span aria-hidden="true">↗</span>}
        </button>
      ))}
      {error && <div role="alert">{t('presentOpenError')}</div>}
    </section>
  )
}
