import { IconMenuOutline20, IconNewChatOutline20 } from '../base/icons.js'
import { useTranslate } from '../../i18n/index.js'
import { newChat } from '../../services/chat/store.js'
import { isAndroidApp } from '../../services/android/bridge.js'
import { useWorkspaceSettings } from '../../services/workspaceSettings.js'
import { IconButton } from '../base/IconButton.js'
import { openMobileSider } from '../sider/mobileSiderState.js'
import { revealWorkspaceFolder } from '../sider/revealWorkspaceFolder.js'
import { WorkspaceIcon } from '../sider/WorkspaceIcon.js'
import styles from './MobileHeader.module.css'

/** 移动端顶栏。加载页只显示侧栏开关，会话页同时显示标题。 */
export const MobileHeader = ({
  title,
  showNewChat = false,
  workspaceId,
}: {
  title?: string
  showNewChat?: boolean
  workspaceId?: string
}) => {
  const t = useTranslate()
  const folderId = useWorkspaceSettings((state) =>
    state.custom.find(({ id }) => id === (title === undefined ? state.activeId : workspaceId))?.id
  )
  const hasActions = title !== undefined || showNewChat
  return (
    <div className={styles.header}>
      <IconButton
        size="xl"
        tone="primary"
        icon={<IconMenuOutline20 />}
        aria-label={t('expandSiderbarButton')}
        onClick={openMobileSider}
      />
      {title === undefined && !showNewChat ? null : <div className={styles.title}>{title}</div>}
      {isAndroidApp && hasActions ? (
        <IconButton
          size="xl"
          tone="primary"
          className={styles.folderButton}
          icon={<WorkspaceIcon name="closed" />}
          tooltip={t(folderId ? 'workspaceRevealFolder' : 'workspaceToolsNeedsFolder')}
          aria-label={t('workspaceRevealFolder')}
          disabled={!folderId}
          onClick={() => {
            if (folderId) {
              revealWorkspaceFolder(folderId)
            }
          }}
        />
      ) : null}
      {hasActions ? (
        <IconButton
          size="xl"
          tone="primary"
          icon={<IconNewChatOutline20 />}
          aria-label={t('newChat')}
          onClick={newChat}
        />
      ) : null}
    </div>
  )
}
