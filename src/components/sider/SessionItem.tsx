import clsx from 'clsx'
import { memo, useState } from 'react'
import { useTranslate } from '../../i18n/index.js'
import {
  IconCopyOutline16,
  IconEditOutline16,
  IconEllipsisOutline16,
  IconTrashOutline16,
} from '../base/icons.js'
import {
  forkSession,
  renameSession,
  setSessionArchived,
  setSessionPinned,
} from '../../services/chat/store.js'
import type { SessionSummary } from '../../services/chat/types.js'
import { isAndroidApp } from '../../services/android/bridge.js'
import { useWorkspaceSettings } from '../../services/workspaceSettings.js'
import { copyText } from '../../utils/clipboard.js'
import { IconButton } from '../base/IconButton.js'
import { Menu } from '../base/Menu.js'
import { showToast } from '../base/toastState.js'
import { WorkspaceIcon } from './WorkspaceIcon.js'
import { revealWorkspaceFolder } from './revealWorkspaceFolder.js'
import styles from './SessionItem.module.css'

export const SessionItem = memo(function SessionItem({
  session,
  active,
  now,
  indented,
  onSelect,
  onForked,
  onRelated,
  isChild,
  onDelete,
}: {
  session: SessionSummary
  active: boolean
  now: number
  indented: boolean
  onSelect: () => void
  onForked: (id: string) => void
  onRelated?: () => void
  isChild: boolean
  onDelete: () => void
}) {
  const t = useTranslate()
  const folderId = useWorkspaceSettings((state) =>
    state.custom.find(({ id }) => id === session.workspaceId)?.id
  )
  const [editing, setEditing] = useState(false)
  const [forking, setForking] = useState(false)
  const displayTitle = session.title || t('untitledChat')
  const pinnedLabel = t(session.pinned ? 'workspaceUnpinSession' : 'workspacePinSession')
  const archiveLabel = t(session.archived ? 'workspaceRestoreSession' : 'workspaceArchiveSession')
  const pinIcon = <WorkspaceIcon name={session.pinned ? 'pinned' : 'pin'} />
  const archiveIcon = <WorkspaceIcon name={session.archived ? 'restore' : 'archive'} />
  const togglePin = () => setSessionPinned(session.id, !session.pinned)
  const toggleArchive = () => setSessionArchived(session.id, !session.archived)
  const fork = async () => {
    setForking(true)
    try {
      const id = await forkSession(session.id, (title) =>
        t('workspaceForkTitle', { title: title || t('untitledChat') })
      )
      if (id) {
        onForked(id)
      } else {
        showToast({ key: 'workspaceForkFailed', type: 'error' })
      }
    } catch {
      showToast({ key: 'workspaceForkFailed', type: 'error' })
    } finally {
      setForking(false)
    }
  }
  const minutes = Math.max(0, Math.floor((now - session.updatedAt) / 60_000))
  const elapsed =
    minutes < 1
      ? t('workspaceTimeNow')
      : minutes < 60
        ? t('workspaceTimeMinutes', { count: minutes })
        : minutes < 24 * 60
          ? t('workspaceTimeHours', { count: Math.floor(minutes / 60) })
          : t('workspaceTimeDays', { count: Math.floor(minutes / (24 * 60)) })

  if (editing) {
    const finish = (title: string) => {
      setEditing(false)
      if (title.trim() && title.trim() !== displayTitle) {
        renameSession(session.id, title.trim())
      }
    }
    return (
      <input
        className={clsx(styles.renameInput, indented && styles.indented)}
        defaultValue={displayTitle}
        autoFocus
        onFocus={(event) => event.target.select()}
        onBlur={(event) => finish(event.target.value)}
        onKeyDown={(event) => {
          if (event.key === 'Enter' && !event.nativeEvent.isComposing) {
            finish(event.currentTarget.value)
          } else if (event.key === 'Escape') {
            setEditing(false)
          }
        }}
      />
    )
  }

  return (
    <div className={clsx(styles.item, active && styles.active, indented && styles.indented)}>
      <button
        type="button"
        className={styles.openSession}
        aria-current={active || undefined}
        onClick={onSelect}
      >
        {session.pinned ? (
          <span className={styles.pinnedMark} title={t('workspacePinSession')}>
            {pinIcon}
          </span>
        ) : null}
        {isChild ? <span className={styles.pinnedMark} aria-label={t('childChat')}>↳</span> : null}
        <span className={styles.title} title={displayTitle}>
          {displayTitle}
        </span>
        <span className={styles.elapsed} aria-hidden>
          {elapsed}
        </span>
      </button>
      <div className={styles.action}>
        <Menu fullHeight
          options={[
            ...(onRelated ? [{ key: 'related', label: t('relatedChats'), icon: <WorkspaceIcon name="fork" />,
              onSelect: onRelated }] : []),
            ...(session.archived
              ? []
              : [{ key: 'pin', label: pinnedLabel, icon: pinIcon, onSelect: togglePin }]),
            {
              key: 'rename',
              label: t('sessionItemMenuRenameOption'),
              icon: <IconEditOutline16 />,
              onSelect: () => setEditing(true),
            },
            {
              key: 'fork',
              label: t('workspaceForkSession'),
              icon: <WorkspaceIcon name="fork" />,
              disabledReason: forking ? t('workspaceForkPending') : undefined,
              onSelect: () => void fork(),
            },
            {
              key: 'copy-id',
              label: t('workspaceCopySessionId'),
              icon: <IconCopyOutline16 />,
              separatorBefore: true,
              onSelect: async () => {
                const copied = await copyText(session.id)
                showToast(copied ? { key: 'copied' } : { key: 'copyFailed', type: 'error' })
              },
            },
            {
              key: 'reveal',
              label: t('workspaceRevealFolder'),
              icon: <WorkspaceIcon name="closed" />,
              disabledReason: !isAndroidApp
                ? t('workspaceNativeUnavailable')
                : folderId ? undefined : t('workspaceToolsNeedsFolder'),
              onSelect: folderId ? () => revealWorkspaceFolder(folderId) : undefined,
            },
            {
              key: 'archive',
              label: archiveLabel,
              icon: archiveIcon,
              onSelect: toggleArchive,
              separatorBefore: true,
            },
            {
              key: 'delete',
              label: t('delete'),
              icon: <IconTrashOutline16 />,
              danger: true,
              onSelect: onDelete,
            },
          ]}
        >
          {({ open, toggle }) => (
            <IconButton
              size="xs"
              icon={<IconEllipsisOutline16 />}
              aria-label={t('workspaceSessionActions', { title: displayTitle })}
              aria-haspopup="menu"
              aria-expanded={open}
              onClick={toggle}
            />
          )}
        </Menu>
        <IconButton
          className={styles.quickAction}
          icon={archiveIcon}
          tooltip={archiveLabel}
          onClick={toggleArchive}
        />
        {session.archived ? null : (
          <IconButton
            className={styles.quickAction}
            icon={pinIcon}
            tooltip={pinnedLabel}
            onClick={togglePin}
          />
        )}
      </div>
    </div>
  )
})
