import { useId, useState } from 'react'
import { useTranslate } from '../../i18n/index.js'
import { useChatStore } from '../../services/chat/store.js'
import { createWorkspace, renameWorkspace, type Workspace } from '../../services/workspaceSettings.js'
import { Button } from '../base/Button.js'
import { Modal } from '../base/Modal.js'
import { showToast } from '../base/toastState.js'
import styles from './Sider.module.css'

export const WorkspaceNameDialog = ({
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
