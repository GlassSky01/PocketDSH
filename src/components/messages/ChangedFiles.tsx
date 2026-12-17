import { useEffect, useId, useState, type ReactNode } from 'react'
import { useTranslate } from '../../i18n/index.js'
import { sortedChanges } from '../../services/chat/workspaceChanges.js'
import type { AssistantMessage } from '../../services/chat/types.js'
import type { WorkspaceDiffHunk, WorkspaceFileChange } from '../../services/api/types.js'
import { Modal } from '../base/Modal.js'
import { FileHistoryDialog } from '../files/FileHistoryDialog.js'
import { callAndroid, isAndroidApp } from '../../services/android/bridge.js'
import { validHunk } from '../../services/api/parseEvent.js'
import { CodeFileIcon, FileIcon } from '../files/FileIcon.js'
import styles from './ChangedFiles.module.css'

const visibleRows = 4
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
  if (file.path.endsWith('/')) {return <span className={styles.status}>{t('fileHistoryFolder')}</span>}
  if (file.state === 'text') {
    return <Counts {...file} />
  }
  return <span className={styles.status}>
    {t(file.state === 'binary' ? 'changedFilesBinary' : file.state === 'oversized'
      ? 'changedFilesOversized' : 'changedFilesUnavailable')}
  </span>
}

const Hunk = ({ hunk }: { hunk: WorkspaceDiffHunk }) => {
  let oldLine = hunk.oldStart
  let newLine = hunk.newStart
  return (
    <>
      <div className={styles.range}>@@ -{hunk.oldStart},{hunk.oldLines} +{hunk.newStart},{hunk.newLines} @@</div>
      {hunk.lines.map((line, index) => {
        const add = line[0] === '+'
        const remove = line[0] === '-'
        return (
          <div key={index} className={styles.line} data-kind={add ? 'add' : remove ? 'remove' : 'context'}>
            <span aria-hidden="true">{add ? '' : oldLine++}</span>
            <span aria-hidden="true">{remove ? '' : newLine++}</span>
            <span aria-hidden="true">{line[0]}</span>
            <span>{line.slice(1)}</span>
          </div>
        )
      })}
    </>
  )
}

type TextChange = Extract<WorkspaceFileChange, { state: 'text' }>

const DiffPage = ({ file, page }: { file: TextChange; page: number }) => {
  const t = useTranslate()
  const [hunks, setHunks] = useState<WorkspaceDiffHunk[] | null | undefined>(file.hunks)
  const [attempt, setAttempt] = useState(0)
  useEffect(() => {
    if (file.hunks?.length || !file.diffRef) {
      return
    }
    let cancelled = false
    void callAndroid<unknown>('workspace.diffPage', { ref: file.diffRef, page })
      .then((value) => {
        if (!cancelled) {
          setHunks(Array.isArray(value) && value.length && value.every(validHunk) ? value : null)
        }
      })
      .catch(() => {
        if (!cancelled) {
          setHunks(null)
        }
      })
    return () => { cancelled = true }
  }, [file.hunks, file.diffRef, page, attempt])
  if (hunks === null) {
    return <div className={styles.notice} role="alert">{t('diffMissing')}
      <button onClick={() => { setHunks(undefined); setAttempt(attempt + 1) }}>{t('retry')}</button>
    </div>
  }
  if (!hunks) {
    return <div className={styles.notice} role="status">{t('diffLoading')}</div>
  }
  return <div className={styles.diff} dir="ltr" tabIndex={0} aria-label={file.path}>
    {hunks.map((hunk, index) => <Hunk key={index} hunk={hunk} />)}
  </div>
}

const DiffViewer = ({ file, close }: { file: TextChange; close: () => void }) => {
  const t = useTranslate()
  const [page, setPage] = useState(0)
  const [wrap, setWrap] = useState(false)
  const pages = file.hunks?.length ? 1 : file.diffPages ?? 1
  return (
    <Modal closable onClose={close} className={styles.viewer} mainClassName={styles.main}
      title={<div className={styles.filename}>{file.path}</div>}>
      <div className={styles.toolbar}>
        <Counts {...file} />
        <button type="button" aria-pressed={wrap} onClick={() => setWrap(!wrap)}>{t('diffWrap')}</button>
      </div>
      {file.diffClipped ? <div className={styles.status}>{t('diffClipped')}</div> : null}
      <div className={styles.viewport} data-wrap={wrap}>
        <DiffPage key={page} file={file} page={page} />
      </div>
      {pages > 1 ? <div className={styles.pager}>
        <button type="button" disabled={page === 0} onClick={() => setPage(page - 1)}>{t('diffPrev')}</button>
        <span aria-live="polite">{page + 1} / {pages}</span>
        <button type="button" disabled={page + 1 >= pages} onClick={() => setPage(page + 1)}>{t('diffNext')}</button>
      </div> : null}
    </Modal>
  )
}

const FileRow = ({ file, single, children }: { file: WorkspaceFileChange; single?: boolean; children: ReactNode }) => {
  const [open, setOpen] = useState(false)
  const t = useTranslate()
  const row = single ? styles.header : styles.row
  if (file.state !== 'text' || (!file.hunks?.length && !file.diffRef)) {
    return <div className={row} title={file.path}>{children}
      {file.state === 'text' && file.diffOmitted ? <span className={styles.status}>{t('changedFilesDiffOmitted')}</span> : null}
    </div>
  }
  return (
    <>
      <button type="button" className={row} aria-haspopup="dialog"
        onClick={() => setOpen(true)} title={file.path}>
        {children}
        <svg className={styles.arrow} viewBox="0 0 16 16" aria-hidden="true">
          <path d="m4 6 4 4 4-4" fill="none" stroke="currentColor" strokeWidth="1.5" />
        </svg>
      </button>
      {open ? <DiffViewer key={file.diffRef ?? file.path} file={file} close={() => setOpen(false)} /> : null}
    </>
  )
}

export function ChangedFiles({ message, session, workspace }: { message: AssistantMessage; session: string; workspace?: string }) {
  const [review, setReview] = useState(false)
  const t = useTranslate()
  const [expanded, setExpanded] = useState(false)
  const id = useId()
  const files = sortedChanges(message)
  if (!files.length) {
    return null
  }

  const single = files.length === 1 ? files[0] : undefined
  const name = single?.path.replace(/\/$/, '').split('/').at(-1) ?? ''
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
  const summary = (
    <>
        <span className={styles.icon} aria-hidden="true">
          {single ? <FileIcon ext={extension} /> : <CodeFileIcon />}
        </span>
        <div className={styles.summary}>
          <div className={styles.title} title={single?.path} aria-label={single?.path}>{title}</div>
          {single ? <FileStats file={single} /> : <Counts {...total} />}
        </div>
    </>
  )
  return (
    <section className={styles.card} aria-label={title} data-changed-files>
      {single ? <FileRow file={single} single>{summary}</FileRow> : <div className={styles.header}>{summary}</div>}
      {single ? null : (
        <ul id={id} className={styles.files}>
          {(expanded ? files : files.slice(0, visibleRows)).map((file) => (
            <li key={file.path}>
              <FileRow file={file}>
                <span className={styles.path}>{file.path}</span>
                <FileStats file={file} />
              </FileRow>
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
      {isAndroidApp && <button className={styles.toggle} type="button" onClick={() => setReview(true)}
        aria-haspopup="dialog">{t('fileHistoryChanges')}</button>}
      {review && <FileHistoryDialog workspace={workspace} session={session} reply={message.id} onClose={() => setReview(false)} />}
    </section>
  )
}
