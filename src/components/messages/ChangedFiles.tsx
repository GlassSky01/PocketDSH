import { useId, useState } from 'react'
import { useTranslate } from '../../i18n/index.js'
import type { RecordedTool, WorkspaceFileChange } from '../../services/api/types.js'
import { CodeFileIcon, FileIcon } from '../files/FileIcon.js'
import styles from './ChangedFiles.module.css'

const visibleRows = 4
const sortedChanges = (tools: RecordedTool[]) => {
  const files = new Map<string, WorkspaceFileChange>()
  for (const tool of tools) {
    const changes = tool.workspaceChanges ?? (tool.workspaceChange && !tool.isError ? [tool.workspaceChange] : [])
    for (const change of changes) {
      if (change.state === 'unchanged') {
        files.delete(change.path)
      } else {
        files.set(change.path, change)
      }
    }
  }
  return [...files.values()].sort((left, right) => left.path < right.path ? -1 : Number(left.path > right.path))
}

const Counts = ({ added, deleted, coarse }: { added: number; deleted: number; coarse?: boolean }) => {
  const t = useTranslate()
  return (
    <span className={styles.counts}
      aria-label={t(coarse ? 'changedFilesEstimatedCounts' : 'changedFilesCounts', { added, deleted })}>
      {coarse ? <span aria-hidden="true">≈</span> : null}
      <span aria-hidden="true" className={styles.added}>+{added}</span>
      <span aria-hidden="true" className={styles.deleted}>-{deleted}</span>
    </span>
  )
}

const FileStats = ({ file }: { file: WorkspaceFileChange }) => {
  const t = useTranslate()
  if (file.state === 'text') {
    return <Counts {...file} />
  }
  return <span className={styles.status}>
    {t(file.state === 'binary' ? 'changedFilesBinary' : file.state === 'oversized'
      ? 'changedFilesOversized' : 'changedFilesUnavailable')}
  </span>
}

export function ChangedFiles({ tools }: { tools: RecordedTool[] }) {
  const t = useTranslate()
  const [expanded, setExpanded] = useState(false)
  const id = useId()
  const files = sortedChanges(tools)
  if (!files.length) {
    return null
  }

  const single = files.length === 1 ? files[0] : undefined
  const name = single?.path.split('/').at(-1) ?? ''
  const extension = name.includes('.') ? name.split('.').at(-1)?.toUpperCase() ?? '' : ''
  const total = { added: 0, deleted: 0, coarse: false }
  for (const file of files) {
    if (file.state !== 'text') {
      continue
    }
    total.added += file.added
    total.deleted += file.deleted
    total.coarse ||= file.coarse === true
  }
  const title = single ? t('changedFileTitle', { name }) : t('changedFilesTitle', { count: files.length })
  return (
    <section className={styles.card} aria-label={title} data-changed-files>
      <div className={styles.header}>
        <span className={styles.icon} aria-hidden="true">
          {single ? <FileIcon ext={extension} /> : <CodeFileIcon />}
        </span>
        <div className={styles.summary}>
          <div className={styles.title} title={single?.path} aria-label={single?.path}>{title}</div>
          {single ? <FileStats file={single} /> : <Counts {...total} />}
        </div>
      </div>
      {single ? null : (
        <ul id={id} className={styles.files}>
          {(expanded ? files : files.slice(0, visibleRows)).map((file) => (
            <li key={file.path}>
              <span className={styles.path} title={file.path}>{file.path}</span>
              <FileStats file={file} />
            </li>
          ))}
        </ul>
      )}
      {files.length > visibleRows ? (
        <button type="button" className={styles.toggle} aria-expanded={expanded} aria-controls={id}
          onClick={() => setExpanded((value) => !value)}>
          {expanded ? t('changedFilesLess') : t('changedFilesMore', { count: files.length - visibleRows })}
        </button>
      ) : null}
    </section>
  )
}
