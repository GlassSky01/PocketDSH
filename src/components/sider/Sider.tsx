import clsx from 'clsx'
import { useEffect, useId, useMemo, useRef, useState } from 'react'
import { useTranslate } from '../../i18n/index.js'
import {
  IconEditOutline16,
  IconEllipsisOutline16,
  IconPanelLeftOutline16,
  IconSearchOutline16,
  IconSettingsOutline16,
  IconTrashOutline16,
  NewChatIcon,
} from '../base/icons.js'
import { WorkspaceIcon } from './WorkspaceIcon.js'
import { setSiderCollapsed } from '../../services/settings.js'
import { callAndroid, isAndroidApp } from '../../services/android/bridge.js'
import {
  createWorkspace,
  DEFAULT_WORKSPACE_ID,
  removeWorkspace,
  renameWorkspace,
  selectWorkspace,
  useWorkspaceSettings,
  type Workspace,
} from '../../services/workspaceSettings.js'
import { newChat, removeSession, selectSession, useChatStore } from '../../services/chat/store.js'
import type { SessionSummary } from '../../services/chat/types.js'
import { createId } from '../../utils/id.js'
import { Button } from '../base/Button.js'
import { IconButton } from '../base/IconButton.js'
import { Menu, type MenuOption } from '../base/Menu.js'
import { Modal } from '../base/Modal.js'
import { showToast } from '../base/toastState.js'
import { openSettings } from '../settings/settingsDialogState.js'
import { closeMobileSider, useMobileSider } from './mobileSiderState.js'
import { SessionItem } from './SessionItem.js'
import { revealWorkspaceFolder } from './revealWorkspaceFolder.js'
import styles from './Sider.module.css'

/** 侧边栏按工作区显示会话，也可切换到按最近活动排列的列表。 */
export const Sider = ({ mobile = false }: { mobile?: boolean }) => {
  const t = useTranslate()
  const sessions = useChatStore((state) => state.sessions)
  const activeId = useChatStore((state) => state.activeId)
  const importingHistory = useChatStore((state) => state.importingHistory)
  const { custom: workspaces, activeId: workspaceId } = useWorkspaceSettings()
  const [expanded, setExpanded] = useState(() => new Set([workspaceId]))
  const activeSessionWorkspace = sessions.find(({ id }) => id === activeId)?.workspaceId
  useEffect(() => {
    if (activeSessionWorkspace) {
      setExpanded((previous) => previous.has(activeSessionWorkspace)
        ? previous
        : new Set([...previous, activeSessionWorkspace])
      )
    }
  }, [activeId, activeSessionWorkspace])
  const [groupByWorkspace, setGroupByWorkspace] = useState(true)
  const [archivedView, setArchivedView] = useState(false)
  const [creatingWorkspace, setCreatingWorkspace] = useState(false)
  const [pickingFolder, setPickingFolder] = useState(false)
  const [renamingWorkspace, setRenamingWorkspace] = useState<Workspace | null>(null)
  const [deletingWorkspace, setDeletingWorkspace] = useState<Workspace | null>(null)
  const [now, setNow] = useState(Date.now)
  const [searchOpen, setSearchOpen] = useState(false)
  const [searchText, setSearchText] = useState('')
  const searchId = useId()
  const searchToggle = useRef<HTMLButtonElement>(null)
  const query = searchText.trim().toLowerCase()
  const { groups, results } = useMemo(() => {
    const folders = [
      { id: DEFAULT_WORKSPACE_ID, name: t(isAndroidApp ? 'workspaceUnassigned' : 'workspaceDefault') },
      ...workspaces.map((workspace) => ({ ...workspace, name: workspace.name || t('workspaceDefault') })),
    ]
    const groups = folders.map((folder) => ({ ...folder, sessions: [] as SessionSummary[] }))
    const byId = new Map(groups.map((group) => [group.id, group]))
    const sorted = sessions.filter((session) => Boolean(session.archived) === archivedView)
    sorted.sort((a, b) => Number(Boolean(b.pinned)) - Number(Boolean(a.pinned)))
    const results = sorted.flatMap((session) => {
      const group = (session.workspaceId && byId.get(session.workspaceId)) || groups[0]
      const title = session.title || t('untitledChat')
      if (
        query &&
        !title.toLowerCase().includes(query) &&
        !group.name.toLowerCase().includes(query)
      ) {
        return []
      }
      group.sessions.push(session)
      return [{ session, workspaceId: group.id }]
    })
    return {
      groups: query
        ? groups.filter(
            (group) => group.sessions.length || group.name.toLowerCase().includes(query)
          )
        : groups,
      results,
    }
  }, [sessions, workspaces, t, query, archivedView])
  const [deleting, setDeleting] = useState<SessionSummary | null>(null)
  const [deletePending, setDeletePending] = useState(false)

  const closeSearch = () => {
    setSearchOpen(false)
    setSearchText('')
  }

  const activateWorkspace = (id: string) => {
    if (importingHistory) {
      return false
    }
    try {
      selectWorkspace(id)
      return true
    } catch {
      showToast({ key: 'workspaceSaveFailed', type: 'error' })
      return false
    }
  }

  const openSession = (id: string, owner: string) => {
    if (activateWorkspace(owner)) {
      setExpanded((previous) => (previous.has(owner) ? previous : new Set([...previous, owner])))
      selectSession(id)
      closeMobileSider()
    }
  }

  const startWorkspaceChat = (id: string) => {
    if (activateWorkspace(id)) {
      setArchivedView(false)
      newChat()
      closeMobileSider()
    }
  }

  const finishWorkspaceCreation = () => {
    setCreatingWorkspace(false)
    closeSearch()
    setArchivedView(false)
    setGroupByWorkspace(true)
    setExpanded((previous) => new Set([...previous, useWorkspaceSettings.getState().activeId]))
    newChat()
  }

  const chooseWorkspaceFolder = async () => {
    if (pickingFolder || importingHistory) {
      return
    }
    const id = createId()
    setPickingFolder(true)
    try {
      const result = await callAndroid<{ name: string } | { cancelled: true }>(
        'workspace.pickFolder',
        { id },
        null
      )
      if ('cancelled' in result) {
        return
      }
      try {
        createWorkspace(result.name, id)
      } catch {
        await callAndroid('workspace.detachFolder', { id }).catch(() => {})
        showToast({ key: 'workspaceSaveFailed', type: 'error' })
        return
      }
      finishWorkspaceCreation()
    } catch {
      showToast({ key: 'workspaceChooseFolderFailed', type: 'error' })
    } finally {
      setPickingFolder(false)
    }
  }

  const workspaceOptions = (workspace: Workspace): MenuOption[] =>
    workspace.id === DEFAULT_WORKSPACE_ID ? [] : [
      {
        key: 'rename',
        label: t('sessionItemMenuRenameOption'),
        icon: <IconEditOutline16 />,
        onSelect: () => setRenamingWorkspace(workspace),
      },
      {
        key: 'reveal',
        label: t('workspaceRevealFolder'),
        icon: <WorkspaceIcon name="closed" />,
        disabledReason: isAndroidApp ? undefined : t('workspaceNativeUnavailable'),
        onSelect: () => revealWorkspaceFolder(workspace.id),
      },
      {
        key: 'delete',
        label: t('workspaceDelete'),
        icon: <IconTrashOutline16 />,
        onSelect: () => setDeletingWorkspace(workspace),
        danger: true,
        separatorBefore: true,
      },
    ]

  const renderSession = (session: SessionSummary, owner: string, indented: boolean) => (
    <SessionItem
      key={session.id}
      session={session}
      active={session.id === activeId}
      now={now}
      indented={indented}
      onSelect={() => openSession(session.id, owner)}
      onForked={(id) => {
        setArchivedView(false)
        closeSearch()
        openSession(id, owner)
      }}
      onDelete={() => setDeleting(session)}
    />
  )

  useEffect(() => {
    let timer: ReturnType<typeof setTimeout>
    const refresh = () => {
      clearTimeout(timer)
      const time = Date.now()
      setNow(time)
      timer = setTimeout(refresh, 60_000 - (time % 60_000))
    }
    const onVisibilityChange = () => {
      if (document.visibilityState === 'visible') {
        refresh()
      }
    }
    refresh()
    document.addEventListener('visibilitychange', onVisibilityChange)
    window.addEventListener('focus', refresh)
    return () => {
      clearTimeout(timer)
      document.removeEventListener('visibilitychange', onVisibilityChange)
      window.removeEventListener('focus', refresh)
    }
  }, [])

  return (
    <aside className={clsx(styles.sider, mobile && styles.mobile)} aria-label={t('sessionHistory')}>
      <div className={styles.top}>
        <div className={styles.appName}>{t('appName')}</div>
        <IconButton
          size="m"
          icon={<IconPanelLeftOutline16 />}
          tooltip={t('collapseSiderbarButton')}
          tooltipPlacement="bottom"
          onClick={() => (mobile ? closeMobileSider() : setSiderCollapsed(true))}
        />
      </div>
      <button
        type="button"
        className={styles.newChat}
        onClick={() => startWorkspaceChat(workspaceId)}
      >
        <span className={styles.newChatIcon}>
          <NewChatIcon />
        </span>
        {t('workspaceNewChat')}
      </button>
      <div className={styles.workspaceHeader}>
        <h2>{t(archivedView ? 'workspaceArchived' : 'workspaceSelect')}</h2>
        <div className={styles.workspaceActions}>
          <button
            type="button"
            className={styles.workspaceAction}
            ref={searchToggle}
            aria-label={t('searchSessions')}
            title={t('searchSessions')}
            aria-expanded={searchOpen}
            aria-controls={searchOpen ? searchId : undefined}
            onClick={() => (searchOpen ? closeSearch() : setSearchOpen(true))}
          >
            <IconSearchOutline16 />
          </button>
          <Menu
            options={[
              {
                key: 'folders',
                label: t('workspaceGroupFolders'),
                icon: <WorkspaceIcon name="closed" />,
                onSelect: () => {
                  setArchivedView(false)
                  setGroupByWorkspace(true)
                },
              },
              {
                key: 'recent',
                label: t('workspaceGroupRecent'),
                icon: <WorkspaceIcon name="list" />,
                onSelect: () => {
                  setArchivedView(false)
                  setGroupByWorkspace(false)
                },
              },
              {
                key: 'archived',
                label: t(archivedView ? 'workspaceShowChats' : 'workspaceShowArchived'),
                icon: <WorkspaceIcon name={archivedView ? 'list' : 'archive'} />,
                separatorBefore: true,
                onSelect: () => setArchivedView(!archivedView),
              },
            ]}
          >
            {({ open, toggle }) => (
              <button
                type="button"
                className={styles.workspaceAction}
                aria-label={t('workspaceGrouping')}
                title={t('workspaceGrouping')}
                aria-haspopup="menu"
                aria-expanded={open}
                onClick={toggle}
              >
                <WorkspaceIcon name="filter" />
              </button>
            )}
          </Menu>
          <button
            type="button"
            className={styles.workspaceAction}
            aria-label={t('workspaceCreate')}
            title={t('workspaceCreate')}
            disabled={importingHistory || pickingFolder}
            onClick={() => isAndroidApp ? void chooseWorkspaceFolder() : setCreatingWorkspace(true)}
          >
            <WorkspaceIcon name="add" />
          </button>
        </div>
      </div>
      {searchOpen ? (
        <input
          id={searchId}
          className={styles.searchInput}
          type="search"
          aria-label={t('searchSessions')}
          placeholder={t('searchSessions')}
          value={searchText}
          autoFocus
          onChange={(event) => setSearchText(event.currentTarget.value)}
          onKeyDown={(event) => {
            if (event.key === 'Escape') {
              event.preventDefault()
              closeSearch()
              searchToggle.current?.focus()
            }
          }}
        />
      ) : null}
      <div className={styles.listWrap}>
        <div className={styles.list}>
          {query &&
          (groupByWorkspace && !archivedView
            ? !groups.some((group) => !isAndroidApp || group.id !== DEFAULT_WORKSPACE_ID || group.sessions.length)
            : results.length === 0) ? (
            <p className={styles.noResults}>{t('noMatchingSessions')}</p>
          ) : null}
          {archivedView && !query && !results.length ? (
            <p className={styles.noResults}>{t('workspaceNoArchived')}</p>
          ) : null}
          {groupByWorkspace && !archivedView
            ? groups.map((group) => {
                if (isAndroidApp && group.id === DEFAULT_WORKSPACE_ID) {
                  return group.sessions.map((session) => renderSession(session, group.id, false))
                }
                const active = workspaceId === group.id
                const open = Boolean(query) || expanded.has(group.id)
                const options = workspaceOptions(group)
                return (
                  <div key={group.id}>
                    <div className={styles.folderLine}>
                      <button
                        type="button"
                        className={clsx(styles.folderRow, active && styles.folderCurrent)}
                        aria-expanded={open}
                        aria-current={active || undefined}
                        disabled={importingHistory}
                        title={group.name}
                        onClick={() => {
                          if (!activateWorkspace(group.id)) {
                            return
                          }
                          closeSearch()
                          setExpanded((previous) => {
                            const next = new Set(previous)
                            if (active && previous.has(group.id) && !query) {
                              next.delete(group.id)
                            } else {
                              next.add(group.id)
                            }
                            return next
                          })
                        }}
                      >
                        <WorkspaceIcon name={open ? 'open' : 'closed'} />
                        <span>{group.name}</span>
                      </button>
                      <div className={styles.folderActions}>
                        {options.length ? (
                          <Menu options={options} variant="workspace">
                            {({ open, toggle }) => (
                              <IconButton
                                icon={<IconEllipsisOutline16 />}
                                aria-label={t('workspaceFolderActions', { title: group.name })}
                                aria-haspopup="menu"
                                aria-expanded={open}
                                disabled={importingHistory}
                                onClick={toggle}
                              />
                            )}
                          </Menu>
                        ) : null}
                        <IconButton
                          icon={<NewChatIcon />}
                          tooltip={t('workspaceFolderNewChat', { title: group.name })}
                          disabled={importingHistory}
                          onClick={() => startWorkspaceChat(group.id)}
                        />
                      </div>
                    </div>
                    {open
                      ? group.sessions.map((session) => renderSession(session, group.id, true))
                      : null}
                  </div>
                )
              })
            : results.map(({ session, workspaceId: owner }) =>
                renderSession(session, owner, false)
              )}
        </div>
      </div>
      <div className={styles.bottom}>
        <button type="button" className={styles.settings} onClick={() => openSettings('general')}>
          <span className={styles.settingsIcon}>
            <IconSettingsOutline16 />
          </span>
          <span className={styles.settingsLabel}>{t('settings')}</span>
        </button>
      </div>
      {creatingWorkspace ? (
        <WorkspaceNameDialog
          onClose={() => setCreatingWorkspace(false)}
          onSaved={finishWorkspaceCreation}
        />
      ) : null}
      {renamingWorkspace ? (
        <WorkspaceNameDialog
          workspace={renamingWorkspace}
          onClose={() => setRenamingWorkspace(null)}
          onSaved={() => setRenamingWorkspace(null)}
        />
      ) : null}
      {deletingWorkspace ? (
        <Modal
          title={t('workspaceDelete')}
          closable
          onClose={() => setDeletingWorkspace(null)}
          footer={
            <>
              <Button variant="outlined" onClick={() => setDeletingWorkspace(null)}>
                {t('cancel')}
              </Button>
              <Button
                variant="danger"
                disabled={importingHistory}
                onClick={() => {
                  try {
                    removeWorkspace(deletingWorkspace.id)
                    if (isAndroidApp) {
                      void callAndroid('workspace.detachFolder', { id: deletingWorkspace.id }).catch(
                        () => showToast({ key: 'workspaceSaveFailed', type: 'error' })
                      )
                    }
                    setExpanded(
                      (previous) =>
                        new Set(
                          [...previous]
                            .filter((id) => id !== deletingWorkspace.id)
                            .concat(DEFAULT_WORKSPACE_ID)
                        )
                    )
                    if (workspaceId === deletingWorkspace.id) {
                      newChat()
                    }
                    closeSearch()
                    setDeletingWorkspace(null)
                  } catch {
                    showToast({ key: 'workspaceSaveFailed', type: 'error' })
                  }
                }}
              >
                {t('delete')}
              </Button>
            </>
          }
        >
          {t(isAndroidApp ? 'workspaceDeleteFolderDescription' : 'workspaceDeleteDescription', { title: deletingWorkspace.name })}
        </Modal>
      ) : null}
      {deleting ? (
        <Modal
          title={t('deleteSessionModalContentTitle')}
          onClose={() => {
            if (!deletePending) {
              setDeleting(null)
            }
          }}
          footer={
            <>
              <Button variant="outlined" disabled={deletePending} onClick={() => setDeleting(null)}>
                {t('cancel')}
              </Button>
              <Button
                variant="danger"
                disabled={deletePending}
                onClick={async () => {
                  setDeletePending(true)
                  try {
                    if (await removeSession(deleting.id)) {
                      setDeleting(null)
                    } else {
                      showToast({ key: 'sessionDeleteFailed', type: 'error' })
                    }
                  } finally {
                    setDeletePending(false)
                  }
                }}
              >
                {t('delete')}
              </Button>
            </>
          }
        >
          {t('deleteSessionWithFilesDescription')}
        </Modal>
      ) : null}
    </aside>
  )
}

const WorkspaceNameDialog = ({
  workspace,
  onClose,
  onSaved,
}: {
  workspace?: Workspace
  onClose: () => void
  onSaved: () => void
}) => {
  const t = useTranslate()
  const formId = useId()
  const inputId = useId()
  const [name, setName] = useState(workspace?.name ?? '')
  const importingHistory = useChatStore((state) => state.importingHistory)
  return (
    <Modal
      title={t(workspace ? 'workspaceRename' : 'workspaceCreate')}
      closable
      onClose={onClose}
      footer={
        <>
          <Button variant="outlined" size="m" onClick={onClose}>
            {t('cancel')}
          </Button>
          <Button type="submit" form={formId} size="m" disabled={importingHistory || !name.trim()}>
            {t(workspace ? 'workspaceSaveName' : 'workspaceCreateAction')}
          </Button>
        </>
      }
    >
      <form
        id={formId}
        className={styles.workspaceForm}
        onSubmit={(event) => {
          event.preventDefault()
          if (importingHistory || !name.trim()) {
            return
          }
          try {
            if (workspace) {
              renameWorkspace(workspace.id, name)
            } else {
              createWorkspace(name)
            }
            onSaved()
          } catch {
            showToast({ key: 'workspaceSaveFailed', type: 'error' })
          }
        }}
      >
        <label htmlFor={inputId}>{t('workspaceName')}</label>
        <input
          id={inputId}
          autoFocus
          value={name}
          onChange={(event) => setName(event.currentTarget.value)}
        />
      </form>
    </Modal>
  )
}

/** 移动端抽屉：浮在页面上方，点空白区域关闭。 */
export const MobileSider = () => {
  const open = useMobileSider((state) => state.open)
  if (!open) {
    return null
  }
  return (
    <>
      <div className={styles.drawerMask} onClick={closeMobileSider} />
      <div className={styles.drawer}>
        <Sider mobile />
      </div>
    </>
  )
}
