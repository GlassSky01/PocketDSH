import { useState } from 'react'
import { useTranslate } from '../../i18n/index.js'
import { isAndroidApp } from '../../services/android/bridge.js'
import { pickWorkspaceFolder } from '../../services/android/workspace.js'
import { moveWorkspaceDraft } from '../../services/chat/drafts.js'
import { useChatStore } from '../../services/chat/store.js'
import { DEFAULT_WORKSPACE_ID, selectWorkspace, useWorkspaceSettings } from '../../services/workspaceSettings.js'
import { Button } from '../base/Button.js'
import { IconAddOutline16, IconChevronDownOutline14 } from '../base/icons.js'
import { Menu, type MenuOption } from '../base/Menu.js'
import { Modal } from '../base/Modal.js'
import { showToast } from '../base/toastState.js'
import { WorkspaceIcon } from '../sider/WorkspaceIcon.js'
import { WorkspaceNameDialog } from '../sider/WorkspaceNameDialog.js'
import styles from './WorkspacePicker.module.css'

// The empty composer selects an existing workspace or adopts a directory in the system picker.
export const WorkspacePicker = () => {
  const t = useTranslate()
  const { activeId, custom } = useWorkspaceSettings()
  const importing = useChatStore((state) => state.importingHistory)
  const [adding, setAdding] = useState(false)
  const [naming, setNaming] = useState(false)
  const [error, setError] = useState<'workspaceSaveFailed' | 'workspaceChooseFolderFailed' | null>(null)
  const defaultName = t(isAndroidApp ? 'workspaceUnassigned' : 'workspaceDefault')
  const name = (activeId === DEFAULT_WORKSPACE_ID ? defaultName : custom.find(({ id }) => id === activeId)?.name)
    || t('workspaceDefault')

  const carryDraft = () => {
    if (useChatStore.getState().activeId !== null) {
      return
    }
    const error = moveWorkspaceDraft(activeId, useWorkspaceSettings.getState().activeId)
    if (error) {
      showToast(error)
    }
  }

  const add = async () => {
    if (adding || useChatStore.getState().importingHistory) {
      return
    }
    setError(null)
    if (!isAndroidApp) {
      setNaming(true)
      return
    }
    setAdding(true)
    try {
      const result = await pickWorkspaceFolder()
      if (result === 'added') {
        carryDraft()
      } else if (result !== 'cancelled') {
        setError(result)
      }
    } finally {
      setAdding(false)
    }
  }
  const choices: MenuOption[] = [
    { id: DEFAULT_WORKSPACE_ID, name: defaultName }, ...custom,
  ].map((workspace) => ({
    key: workspace.id,
    label: workspace.name || t('workspaceDefault'),
    icon: <WorkspaceIcon name="closed" />,
    selected: workspace.id === activeId,
    onSelect: () => {
      if (!useChatStore.getState().importingHistory) {
        try {
          if (selectWorkspace(workspace.id)) {
            carryDraft()
          }
        } catch {
          showToast({ key: 'workspaceSaveFailed', type: 'error' })
        }
      }
    },
  }))
  const trigger = ({ open, toggle }: { open: boolean; toggle: () => void }) => (
    <button
      type="button"
      className={styles.trigger}
      aria-label={`${t('composerWorkspace')} · ${name}`}
      aria-haspopup={isAndroidApp && !custom.length ? 'dialog' : 'menu'}
      aria-expanded={open}
      disabled={importing || adding}
      onClick={toggle}
    >
      <WorkspaceIcon name="open" />
      <span>{name}</span>
      <IconChevronDownOutline14 />
    </button>
  )
  return (
    <div className={styles.picker}>
      {isAndroidApp && !custom.length ? trigger({ open: false, toggle: () => void add() }) : (
        <Menu variant="workspace" options={[...choices, {
          key: 'add',
          icon: <IconAddOutline16 />,
          label: t(isAndroidApp ? 'composerAddWorkspace' : 'workspaceCreate'),
          separatorBefore: true,
          onSelect: () => void add(),
        }]}>
          {trigger}
        </Menu>
      )}
      {naming ? (
        <WorkspaceNameDialog
          onClose={() => setNaming(false)}
          onSaved={() => {
            carryDraft()
            setNaming(false)
          }}
        />
      ) : null}
      {error ? (
        <Modal
          title={t('composerAddWorkspace')}
          onClose={() => setError(null)}
          footer={<>
            <Button variant="outlined" onClick={() => setError(null)}>{t('cancel')}</Button>
            <Button disabled={importing} onClick={() => void add()}>{t('composerChooseAgain')}</Button>
          </>}
        >
          {t(error)}
        </Modal>
      ) : null}
    </div>
  )
}
