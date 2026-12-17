import item from './SessionItem.module.css'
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
import { WorkspaceNameDialog } from './WorkspaceNameDialog.js'
import { pickWorkspaceFolder } from '../../services/android/workspace.js'
import { setSiderCollapsed } from '../../services/settings.js'
import { callAndroid, isAndroidApp } from '../../services/android/bridge.js'
import {
  DEFAULT_WORKSPACE_ID,
  removeWorkspace,
  selectWorkspace,
  useWorkspaceSettings,
  type Workspace,
} from '../../services/workspaceSettings.js'
import { loadSidebarSession, newChat, removeSession, selectSession, useChatStore } from '../../services/chat/store.js'
import { indexSessionLinks } from '../../services/chat/sessionRelations.js'
import type { SessionSummary } from '../../services/chat/types.js'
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
  // Browsing folders must not switch the workspace that owns the unsent draft.
  const [browsing, setBrowsing] = useState<string | null>(null)
  const currentFolder = workspaces.find(({ id }) => id === browsing)?.id ?? workspaceId
  useEffect(() => {setBrowsing(null)}, [activeId, workspaceId])
  const [expanded, setExpanded] = useState(() => new Set([workspaceId]))
  const activeSessionWorkspace = activeId === null ? workspaceId : sessions.find(({ id }) => id === activeId)?.workspaceId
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
  const links = useMemo(() => indexSessionLinks(sessions), [sessions])
  const [related, setRelated] = useState<{ id: string; owner: string } | null>(null)
  const linked = related && links.get(related.id)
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
      setBrowsing(null)
      return true
    } catch {
      showToast({ key: 'workspaceSaveFailed', type: 'error' })
      return false
    }
  }

  const [switching, setSwitching] = useState(false)
  const pendingSwitch = useRef<AbortController | null>(null)
  useEffect(() => {
    const cancel = () => {
      pendingSwitch.current?.abort()
      pendingSwitch.current = null
    }
    const unsubscribe = mobile ? useMobileSider.subscribe(({ open }) => {
      if (!open) {
        cancel()
        setSwitching(false)
      }
    }) : undefined
    return () => {
      unsubscribe?.()
      cancel()
    }
  }, [mobile])

  const openSession = async (id: string, owner: string) => {
    if (pendingSwitch.current) {return}
    const request = new AbortController()
    pendingSwitch.current = request
    setSwitching(true)
    try {
      const result = await loadSidebarSession(id)
      if (request.signal.aborted || result === 'cancelled') {return}
      if (result === 'failed') {
        showToast({ key: 'sessionLoadFailed', type: 'error' })
        return
      }
      if (activateWorkspace(owner)) {
        setExpanded((previous) => (previous.has(owner) ? previous : new Set([...previous, owner])))
        selectSession(id)
        closeMobileSider()
      }
    } finally {
      if (pendingSwitch.current === request) {
        pendingSwitch.current = null
        setSwitching(false)
      }
    }
  }

  const startWorkspaceChat = (id: string) => {
    if (activateWorkspace(id)) {
      closeSearch()
      setExpanded((previous) => new Set([...previous, id]))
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
    setPickingFolder(true)
    try {
      const result = await pickWorkspaceFolder()
      if (result === 'added') {
        finishWorkspaceCreation()
      } else if (result !== 'cancelled') {
        showToast({ key: result, type: 'error' })
      }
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

  const placeholder = (indented: boolean) => activeId === null && !query && !archivedView && (
    <div className={clsx(item.item, item.active, indented && item.indented)}>
      <button type="button" className={item.openSession} aria-current="page" onClick={() => startWorkspaceChat(workspaceId)}>
        <span className={item.title}>{t('workspaceNewChat')}</span>
      </button>
    </div>
  )

  const renderSession = (session: SessionSummary, owner: string, indented: boolean) => (
    <SessionItem
      key={session.id}
      session={session}
      active={session.id === activeId}
      now={now}
      indented={indented}
      onSelect={() => openSession(session.id, owner)}
      isChild={!!links.get(session.id)?.parent}
      onRelated={links.has(session.id) ? () => setRelated({ id: session.id, owner }) : undefined}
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
    <aside
      ref={(node) => {if (node) {node.inert = switching}}}
      aria-busy={switching}
      className={clsx(styles.sider, mobile && styles.mobile)} aria-label={t('sessionHistory')}>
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
        onClick={() => startWorkspaceChat(currentFolder)}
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
          {!groupByWorkspace && placeholder(false)}
          {groupByWorkspace && !archivedView
            ? groups.map((group) => {
                if (isAndroidApp && group.id === DEFAULT_WORKSPACE_ID) {
                  return <div key={group.id}>
                    {workspaceId === group.id && placeholder(false)}
                    {group.sessions.map((session) => renderSession(session, group.id, false))}
                  </div>
                }
                const active = currentFolder === group.id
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
                          setBrowsing(group.id)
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
                          <Menu options={options} variant="workspace" fullHeight>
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
                    {open && workspaceId === group.id && placeholder(true)}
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
      {related && linked ? (
        <Modal title={t('relatedChats')} onClose={() => setRelated(null)}>
          <div className={styles.related}>
            {[...(linked.parent ? [linked.parent] : []), ...linked.children].map((session) => (
              <button key={session.id} type="button" onClick={() => {
                setRelated(null)
                void openSession(session.id, related.owner)
              }}>
                <small>{t(linked.parent === session ? 'parentChat' : 'childChat')}</small>
                <span>{session.title || session.relation?.label || t('untitledChat')}</span>
              </button>
            ))}
          </div>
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
