import { useEffect, useState } from 'react'
import { useTranslate } from '../../i18n/index.js'
import { callAndroid } from '../../services/android/bridge.js'
import { formatSize } from '../../services/attachments.js'
import { useChatStore } from '../../services/chat/store.js'
import { Modal } from '../base/Modal.js'
import { Button } from '../base/Button.js'
import styles from './FileHistoryDialog.module.css'

type Item = {
  id: string
  path: string
  folder: boolean
  kind: 'created' | 'modified' | 'deleted' | 'conflict' | 'moved'
  at: number
  bytes: number
  count: number
}
type Page = { revision?: string; items: Item[]; more: boolean; total?: number }
type Target = Item | 'all'

export function FileHistoryDialog({ session, workspace, reply, readOnly, onClose }: {
  session?: string
  workspace?: string
  reply?: string
  readOnly?: boolean
  onClose: () => void
}) {
  const t = useTranslate()
  const undo = !!reply
  const [offset, setOffset] = useState(0)
  const [refresh, setRefresh] = useState(0)
  const [page, setPage] = useState<Page>()
  const [target, setTarget] = useState<Target>()
  const [saving, setSaving] = useState(false)
  const [error, setError] = useState('')
  const [done, setDone] = useState(false)
  const locked = useChatStore((state) => !!session && state.sessionCache[session]?.filePolicy === 'read-only')
  const busy = useChatStore((state) => state.importingHistory || !!session && Object.hasOwn(state.streaming, session))
  const blocked = locked || readOnly || busy
  const close = () => {
    if (saving) {return}
    if (target) {setTarget(undefined)}
    else {onClose()}
  }

  useEffect(() => {
    let live = true
    setPage(undefined)
    setError('')
    void callAndroid<Page>('workspace.history', { action: undo ? 'review' : 'trash', session, reply, workspace, offset })
      .then((data) => {
        if (!live) {return}
        if (!data.items.length && offset) {setOffset(0)}
        else {setPage(data)}
      })
      .catch(() => {if (live) {setError('load')}})
    return () => { live = false }
  }, [session, reply, workspace, offset, refresh, undo])

  const apply = async () => {
    if (blocked || !page || !target || saving) {return}
    setSaving(true)
    setDone(false)
    try {
      await callAndroid('workspace.history', {
        action: undo ? 'undo' : 'restore', workspace, session, reply, revision: page.revision,
        id: target === 'all' ? undefined : target.id, all: target === 'all', allowWrite: true,
      }, null)
      setDone(true)
      setOffset(0)
      setRefresh((n) => n + 1)
    } catch (e) {
      setError(e instanceof Error ? e.message : 'error')
    } finally {
      setSaving(false)
      setTarget(undefined)
    }
  }

  const choose = (item: Target) => {setError(''); setDone(false); setTarget(item)}
  const kind = (item: Item) => t(item.kind === 'moved' ? 'fileHistoryMoved' : item.kind === 'created' ? 'fileHistoryCreated' : item.kind === 'conflict' ?
    'fileHistoryConflict' : item.kind === 'deleted' ? 'fileHistoryDeleted' : 'fileHistoryEdited')
  const action = t(undo ? 'fileHistoryUndo' : 'fileHistoryRestore')
  const message = error.startsWith('BACKUP_CHANGED ') ? t('fileHistoryChanged', { path: error.slice(15) })
    : error === 'BACKUP_EXPIRED' ? t('fileHistoryExpired')
    : error === 'BACKUP_GRANT' ? t('fileHistoryGrant')
    : error === 'BACKUP_LIMIT' || error.startsWith('[limit]') ? t('fileHistoryLimit')
    : t('fileHistoryFailed')
  const footer = target ? <>
    <Button size="m" variant="outlined" disabled={saving} onClick={close}>{t('cancel')}</Button>
    <Button size="m" disabled={saving || blocked} onClick={() => void apply()}>
      {saving ? t('fileHistorySaving') : target === 'all' ? t('fileHistoryUndoAll') : action}
    </Button>
  </> : undo && !!page?.items.length ?
    <Button size="m" disabled={!!blocked} onClick={() => choose('all')}>{t('fileHistoryUndoAll')}</Button> : null

  return (
    <Modal title={t(undo ? 'fileHistoryChanges' : 'fileHistoryTrash')} closable={!saving} onClose={close}
      className={styles.dialog} mainClassName={styles.main} footer={footer}>
      {blocked && <p className={styles.hint}>{t(busy ? 'contextCompactBusy' : 'fileHistoryReadOnly')}</p>}
      {error && <div role="alert" className={styles.error}>
        <p>{message}</p>
        <button type="button" onClick={() => setRefresh((n) => n + 1)}>{t('fileHistoryRefresh')}</button>
      </div>}
      {done && <p role="status">{t(undo ? 'fileHistoryUndone' : 'fileHistoryRestored')}</p>}
      {target ? <div className={styles.confirm}>
        {target === 'all' ? <strong>{t('fileHistoryConfirmAll', { count: page?.total ?? 0 })}</strong> : <>
          <strong><bdi>{target.path}</bdi></strong>
          <p>{t(target.kind === 'moved' ? 'fileHistoryConfirmMove' : undo ? target.kind === 'created' ? 'fileHistoryConfirmRemove' : 'fileHistoryConfirmUndo' : 'fileHistoryConfirmRestore')}</p>
        </>}
        <p>{t('fileHistorySafety')}</p>
      </div> : <>
        <p className={styles.hint}>{t(undo ? 'fileHistoryUndoHint' : 'fileHistoryTrashHint')}</p>
        {!page && !error && <p role="status">{t('fileHistoryLoading')}</p>}
        {page && !page.items.length && <p>{t(undo ? 'fileHistoryNone' : 'fileHistoryEmpty')}</p>}
        <ul className={styles.list}>
          {page?.items.map((item) => (
            <li key={item.id}>
              <div>
                <bdi>{item.path}</bdi>
                <small>{undo ? kind(item) : new Date(item.at).toLocaleString()}
                  {item.count > 1 && ' · ' + t('fileHistoryCount', { count: item.count })}
                  {item.kind !== 'created' && (!item.folder || item.bytes > 0) && ' · ' + formatSize(item.bytes)}
                </small>
              </div>
              <button type="button" aria-label={action + ' ' + item.path}
                disabled={!!blocked || item.kind === 'conflict'} onClick={() => choose(item)}>{action}</button>
            </li>
          ))}
        </ul>
        {page && (offset > 0 || page.more) && <div className={styles.pages}>
          <button type="button" disabled={!offset} onClick={() => setOffset(offset - 50)}>{t('diffPrev')}</button>
          <span>{1 + offset / 50}</span>
          <button type="button" disabled={!page.more} onClick={() => setOffset(offset + 50)}>{t('diffNext')}</button>
        </div>}
      </>}
    </Modal>
  )
}
