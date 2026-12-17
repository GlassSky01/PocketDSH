import clsx from 'clsx'
import { Modal } from '../base/Modal.js'
import { Button } from '../base/Button.js'
import { memo, useCallback, useRef, useState } from 'react'
import {
  IconChevronDownOutline14,
  IconPaperclipOutline16,
  IconTrashOutline16,
  IconAddOutline16,
  IconDataOutline16,
  IconSendOutline16,
  IconStopFill16,
} from '../base/icons.js'
import { officialPreset, resolvePreset, usePresetSettings } from '../../services/presetSettings.js'
import { useAgentSettings, type FilePolicy } from '../../services/agentSettings.js'
import { isAndroidApp } from '../../services/android/bridge.js'
import { calendarAvailable } from '../../services/chat/schedules.js'
import { DEFAULT_WORKSPACE_ID, useWorkspaceSettings } from '../../services/workspaceSettings.js'
import {
  resolveModel,
  supportsDeepSeekChatExtras,
  useModelSettings,
} from '../../services/modelSettings.js'
import { useIsMobile } from '../../app/viewport.js'
import {
  controlGoal, setCollaboration, setSessionPreset, setFilePolicy, compactSession,
  getSessionModelConnection,
  sendMessage,
  stopReply,
  useChatStore,
} from '../../services/chat/store.js'
import {
  addDraftFiles,
  EMPTY_DRAFT,
  getDraft,
  getDraftId,
  prepareDraftMessage,
  removeDraftAttachment,
  retryDraftAttachment,
  setDraftText, setDraftCollaboration, setDraftPreset, setDraftPolicy,
  useDrafts,
} from '../../services/chat/drafts.js'
import { stopReadAloud } from '../../services/speech/readAloud.js'
import { Menu } from '../base/Menu.js'
import { ensureApiKey } from '../settings/settingsDialogState.js'
import { DragMask, useFileDrop } from './DragMask.js'
import { showToast } from '../base/toastState.js'
import { ACCEPT, useUploads } from '../../services/attachments.js'
import { DraftAttachments } from './DraftAttachments.js'
import { AgentPanel, AgentIcon } from './AgentPanel.js'
import { FileHistoryDialog } from '../files/FileHistoryDialog.js'
import { ScheduleIcon, SchedulePanel } from './SchedulePanel.js'
import { SkillMenu } from './SkillMenu.js'
import { ModelPicker } from './ModelPicker.js'
import { useTranslate } from '../../i18n/index.js'
import picker from './ModelPicker.module.css'
import styles from './ChatInput.module.css'

const permissions = [
  ['read-only', 'agentFileRead'],
  ['ask', 'agentFileAsk'],
  ['workspace-write', 'agentFileWrite'],
  ['danger-full-access', 'agentFullAccess'],
] as const

function PermissionIcon({ policy }: { policy: FilePolicy }) {
  return (
    <svg width="18" height="18" viewBox="0 0 20 20" fill="none" stroke={policy === 'danger-full-access' ? '#dc4545' : 'currentColor'}
      strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
      <path d={policy === 'ask' ? 'M17 8V5L10 2 3 5v4c0 4 3 7 7 9' : 'M10 2 3 5v4c0 4 3 7 7 9 4-2 7-5 7-9V5Z'} />
      {policy === 'read-only' ? <path d="m6.5 10 2.3 2.3 4.7-5" /> : policy === 'ask'
        ? <path d="M7 8h6m-6 3h3m3 5 5-5m-5 6h5" /> : <path d="M10 6v5m0 2.5v.1" />}
    </svg>
  )
}

const TEXT_FILE_TYPES = 'text/*,.txt,.md,.csv,.json,.jsonl,.xml,.yaml,.yml,.log,.ts,.tsx,.js,.java,.kt,.py'
const MAX_DRAFT_FILE_BYTES = 128 * 1024

/** 输入框与模型、附件、发送和停止入口。 */
export const ChatInput = memo(function ChatInput({ sessionId }: { sessionId: string | null }) {
  const draftId = useWorkspaceSettings((state) => getDraftId(sessionId, state.activeId))
  const t = useTranslate()
  const presets = usePresetSettings()
  const draftPreset = useDrafts((state) => state.drafts.get(draftId)?.presetId)
  const sessionPreset = useChatStore((state) => sessionId ? state.sessionCache[sessionId]?.presetId : undefined)
  const disabled = useChatStore((state) => state.importingHistory || !!(sessionId && state.streaming[sessionId]))
  const selected = resolvePreset(sessionId ? sessionPreset : draftPreset ?? presets.activeId, presets)
  const options = [officialPreset, ...presets.custom].map(({ id, title }) => ({
    key: id,
    label: id === officialPreset.id ? t('presetOfficial') : title,
    icon: null,
    selected: id === selected.id,
    onSelect: () => sessionId ? setSessionPreset(sessionId, id) : setDraftPreset(draftId, id),
  }))
  const label = options.find((option) => option.selected)?.label
  // 切换目标时重置输入框 DOM 状态；文字与附件由草稿服务保留。
  return <>
    <div className={clsx(styles.preset, sessionId && styles.floatingPreset)}>
      <Menu key={draftId} side="top" centered options={options}>
        {({ open, toggle }) => (
          <button type="button" className={clsx(styles.toggle, picker.trigger)}
            aria-label={t('presetChoiceLabel') + ' · ' + label} aria-haspopup="menu" aria-expanded={open}
            disabled={disabled} onClick={toggle}>
            <span className={picker.triggerLabel}>{label}</span>
            <span className={picker.triggerChevron}><IconChevronDownOutline14 /></span>
          </button>
        )}
      </Menu>
    </div>
    <Input key={draftId} sessionId={sessionId} draftId={draftId} />
  </>
})

const Input = ({ sessionId, draftId }: { sessionId: string | null; draftId: string }) => {
  const t = useTranslate()
  const draft = useDrafts((state) => state.drafts.get(draftId) ?? EMPTY_DRAFT)
  const { text, attachments } = draft
  const setText = (value: string) => setDraftText(draftId, value)
  const draftReady = useUploads((state) => prepareDraftMessage(draft, state.tasks) !== null)
  const streaming = useChatStore(
    (state) => sessionId !== null && Object.hasOwn(state.streaming, sessionId)
  )
  const importingHistory = useChatStore((state) => state.importingHistory)
  const isMobile = useIsMobile()
  const selection = useChatStore((state) =>
    sessionId === null ? undefined : state.sessionCache[sessionId]?.modelSelection
  )
  const session = useChatStore((state) => sessionId ? state.sessionCache[sessionId] : undefined)
  const lastCreated = useAgentSettings((state) => state.lastCreatedPolicy)
  const policy = session?.filePolicy ?? draft.filePolicy ?? lastCreated
  const [agentsOpen, setAgentsOpen] = useState(false)
  const [calendarOpen, setCalendarOpen] = useState(false)
  const [trashOpen, setTrashOpen] = useState(false)
  const collaboration = sessionId ? session?.collaboration : draft.collaboration
  const workspace = useWorkspaceSettings((state) => state.custom.find((item) =>
    item.id === (sessionId ? session?.workspaceId : state.activeId))?.id)
  const supportsChatExtras = useModelSettings((state) => {
    const { provider, model } = resolveModel(state, selection)
    return supportsDeepSeekChatExtras(provider, model.id)
  })
  const fileInputRef = useRef<HTMLInputElement>(null)
  const textareaRef = useRef<HTMLTextAreaElement>(null)

  const acceptFiles = async (files: File[]) => {
    if (
      files.length === 0 ||
      useChatStore.getState().importingHistory
    ) {
      return
    }
    if (!supportsChatExtras) {
      if (!isAndroidApp) {
        return
      }
      try {
        if (files.reduce((total, file) => total + file.size, 0) > MAX_DRAFT_FILE_BYTES) {
          throw new Error('Selected text is too large.')
        }
        const textFiles = await Promise.all(files.map(async (file) => {
          const content = new TextDecoder('utf-8', { fatal: true }).decode(await file.arrayBuffer())
          if (content.includes('\u0000')) {
            throw new Error('The selected file is not text.')
          }
          return `[${t('uploadFile')} ${JSON.stringify(file.name)}]\n${content}`
        }))
        if (!useChatStore.getState().importingHistory) {
          setText([getDraft(draftId).text, ...textFiles].filter(Boolean).join('\n\n'))
        }
      } catch {
        showToast({ key: 'workspaceTextFileFailed', type: 'error' })
      }
      return
    }
    if (!ensureApiKey(sessionId)) {
      return
    }
    const error = addDraftFiles(draftId, files, getSessionModelConnection(sessionId).apiKey)
    if (error) {
      showToast(error)
    }
  }
  const retryFile = useCallback(
    (id: string) => {
      if (supportsChatExtras && !useChatStore.getState().importingHistory && ensureApiKey(sessionId)) {
        retryDraftAttachment(draftId, id, getSessionModelConnection(sessionId).apiKey)
      }
    },
    [draftId, sessionId, supportsChatExtras]
  )
  const removeFile = useCallback(
    (id: string) => {
      if (!useChatStore.getState().importingHistory) {
        removeDraftAttachment(draftId, id)
      }
    },
    [draftId]
  )
  const dragging = useFileDrop(acceptFiles)

  // 排队、上传中或上传失败的附件都留在输入框，全部上传成功后才能发送
  const canSend = !importingHistory && !streaming && draftReady

  const [cap, setCap] = useState('256')
  const [fullAccessTarget, setFullAccessTarget] = useState<string>()
  const [confirmedGoal, setConfirmedGoal] = useState<string>()
  const send = (confirmation?: string) => {
    const prepared = prepareDraftMessage(getDraft(draftId), useUploads.getState().tasks)
    if (useChatStore.getState().importingHistory || !prepared) {
      return
    }
    if (isAndroidApp && !prepared.files.length && /^\/goal(?:\s|$)/.test(prepared.text)) {
      const command = prepared.text.slice(5).trim()
      if (command === 'pause' || command === 'resume' || command === 'clear' || command === 'complete') {
        if (session?.goal && (command !== 'resume' || ensureApiKey(session.id))) {
          controlGoal(session.id, command)
          setText('')
        } else {showToast({ key: 'goalHelp' })}
        return
      }
      if (!command || (session?.goal && session.goal.phase !== 'complete')) {
        showToast({ key: 'goalHelp' })
        return
      }
      if (confirmation !== prepared.text) {
        setConfirmedGoal(prepared.text)
        return
      }
    }
    if (prepared.text === '/compact' && prepared.files.length === 0) {
      if (!ensureApiKey(sessionId)) {
        return
      }
      setText('')
      void compactSession(sessionId).then((result) => {
        if (result === 'done') {
          showToast({ key: 'contextCompactDone' })
        } else if (result === 'empty') {
          showToast({ key: 'contextCompactEmpty' })
        } else if (result === 'busy') {
          showToast({ key: 'contextCompactBusy' })
        } else if (result === 'failed') {
          showToast({ key: 'contextSummaryUnavailable', type: 'error' })
        }
      })
      return
    }
    // 文本与上传完成态由提交动作读取最新快照，不使用上一次渲染的草稿。
    if (!ensureApiKey(sessionId) || !sendMessage(sessionId, confirmation ? Number(cap) : undefined)) {
      return
    }
    stopReadAloud()
    if (isMobile) {
      textareaRef.current?.blur()
    } else {
      textareaRef.current?.focus()
    }
  }

  return (
    <div
      className={clsx(styles.wrapper, sessionId === null ? styles.home : styles.session)}
      onClick={(event) => {
        if (event.target === event.currentTarget) {
          textareaRef.current?.focus({ preventScroll: true })
        }
      }}
    >
      {isAndroidApp && !streaming && <SkillMenu workspace={workspace} text={text} select={(value) => {
        setText(value)
        textareaRef.current?.focus()
      }} />}
      <DraftAttachments items={attachments} onRetry={retryFile} onRemove={removeFile} />
      <div className={styles.textareaWrapper}>
        <textarea
          ref={textareaRef}
          className={styles.textarea}
          placeholder={t('chatInputPlaceholderChat')}
          rows={2}
          enterKeyHint="enter"
          // 移动端不自动聚焦，避免一打开就弹出键盘
          autoFocus={!isMobile}
          disabled={importingHistory}
          value={text}
          onChange={(event) => setText(event.target.value)}
          onMouseDown={(event) => {
            // 首次点击时手动聚焦，避免 Safari 把整个页面滚到输入框位置。
            if (isMobile && event.button === 0 && document.activeElement !== event.currentTarget) {
              event.preventDefault()
              event.currentTarget.focus({ preventScroll: true })
            }
          }}
          onPaste={(event) => {
            const files = Array.from(event.clipboardData.files)
            if (files.length > 0) {
              event.preventDefault()
              acceptFiles(files)
            }
          }}
        />
        <div className={styles.mirror} aria-hidden>
          {`${text}\n`}
        </div>
      </div>
      <div className={styles.functionRow}>
        <Menu
          side="top"
          options={[
            {
              key: 'attachment',
              icon: <IconPaperclipOutline16 />,
              label: t(supportsChatExtras ? 'composerAddFiles' : 'workspaceOpenTextFile'),
              disabledReason: !supportsChatExtras && !isAndroidApp ? t('providerTextOnly') : undefined,
              onSelect: () => fileInputRef.current?.click(),
            },
            ...(isAndroidApp ? [{
              key: 'trash', label: t('fileHistoryTrash'), icon: <IconTrashOutline16 />,
              onSelect: () => setTrashOpen(true),
            }, {
              key: 'collaboration', label: t('collaboration'), icon: <AgentIcon />,
              selected: !!collaboration, onSelect: () => setAgentsOpen(true),
            }, {
              key: 'skills', label: t('skillMenu'), icon: <IconDataOutline16 />,
              disabledReason: streaming ? t('contextCompactBusy') : undefined,
              onSelect: () => {setText(text.trim() ? text.trimEnd() + ' /' : '/'); textareaRef.current?.focus()},
            }] : []),
            ...(isAndroidApp && calendarAvailable(session, workspace, DEFAULT_WORKSPACE_ID) ? [{
              key: 'calendar', label: t('scheduledTasks'), icon: <ScheduleIcon />,
              onSelect: () => setCalendarOpen(true),
            }] : []),
            ...(sessionId === null ? [] : [{
              key: 'compact',
              icon: <IconDataOutline16 />,
              label: t('composerCompact'),
              separatorBefore: true,
              disabledReason: streaming ? t('contextCompactBusy')
                : text.trim() || attachments.length ? t('composerCommandNeedsEmptyDraft') : undefined,
              onSelect: () => {
                setText('/compact')
                if (!isMobile) {
                  textareaRef.current?.focus()
                }
              },
            }]),
          ]}
        >
          {({ open, toggle }) => (
            <button
              type="button"
              className={styles.addButton}
              aria-label={t('composerAdd')}
              aria-haspopup="menu"
              aria-expanded={open}
              disabled={importingHistory}
              onClick={toggle}
            >
              <IconAddOutline16 />
            </button>
          )}
        </Menu>
        <input
          ref={fileInputRef}
          type="file"
          multiple
          hidden
          accept={supportsChatExtras ? ACCEPT : TEXT_FILE_TYPES}
          onChange={(event) => {
            acceptFiles(Array.from(event.target.files ?? []))
            event.target.value = ''
          }}
        />
        {isAndroidApp && <Menu side="top" options={permissions.map(([key, label]) => ({
          key, label: t(label), icon: <PermissionIcon policy={key} />, selected: key === policy,
          onSelect: () => {
            if (key === 'danger-full-access' && key !== policy) {
              setFullAccessTarget(sessionId ?? draftId)
            } else if (sessionId) {setFilePolicy(sessionId, key)}
            else {setDraftPolicy(draftId, key)}
          },
        }))}>
          {({ open, toggle }) => (
            <button type="button" className={styles.addButton} aria-haspopup="menu" aria-expanded={open}
              aria-label={t('agentFilePolicy') + ' · ' + t(permissions.find(([key]) => key === policy)?.[1] ?? 'agentFileRead')}
              disabled={streaming || importingHistory} onClick={toggle}>
              <PermissionIcon policy={policy} />
            </button>
          )}
        </Menu>}
        <div className={styles.right}>
          <ModelPicker sessionId={sessionId} />
          {streaming && sessionId ? (
            <button
              type="button"
              className={styles.sendButton}
              aria-label={t('chatInputStopButtonTooltip')}
              onClick={() => {
                stopReadAloud()
                stopReply(sessionId)
              }}
            >
              <IconStopFill16 />
            </button>
          ) : (
            <button
              type="button"
              className={clsx(styles.sendButton, !canSend && styles.disabled)}
              aria-label={t('send')}
              aria-disabled={!canSend}
              onClick={() => send()}
            >
              <IconSendOutline16 />
            </button>
          )}
        </div>
      </div>
      {trashOpen && <FileHistoryDialog session={sessionId ?? undefined} workspace={workspace}
        readOnly={policy === 'read-only'} onClose={() => setTrashOpen(false)} />}
      {calendarOpen && session && <SchedulePanel session={session.id} workspace={workspace}
        settings={{modelSelection: getSessionModelConnection(session.id).selection,
          presetId: resolvePreset(session.presetId).id, filePolicy: policy}}
        onClose={() => setCalendarOpen(false)} />}
      {agentsOpen && <AgentPanel session={sessionId} workspace={workspace} settings={collaboration} busy={streaming}
        change={(value) => sessionId ? setCollaboration(sessionId, value) : setDraftCollaboration(draftId, value)}
        onClose={() => setAgentsOpen(false)} />}
      {fullAccessTarget !== undefined && fullAccessTarget === (sessionId ?? draftId) &&
        <Modal title={t('agentFullAccess')} onClose={() => setFullAccessTarget(undefined)}
          footer={<>
            <Button variant="outlined" onClick={() => setFullAccessTarget(undefined)}>{t('cancel')}</Button>
            <Button variant="dangerOutlined" onClick={() => {
              setFullAccessTarget(undefined)
              if (sessionId) {setFilePolicy(sessionId, 'danger-full-access')}
              else {setDraftPolicy(draftId, 'danger-full-access')}
            }}>{t('confirm')}</Button>
          </>}>
          <p>{t('fullAccessWarning')}</p>
        </Modal>}
      {confirmedGoal && <Modal title={t('goalCreate')} onClose={() => setConfirmedGoal(undefined)}
        footer={<>
          <Button variant="outlined" onClick={() => setConfirmedGoal(undefined)}>{t('cancel')}</Button>
          <Button disabled={!Number.isSafeInteger(Number(cap)) || Number(cap) < 1}
            onClick={() => {setConfirmedGoal(undefined); send(confirmedGoal)}}>{t('confirm')}</Button>
        </>}>
        <p>{confirmedGoal.slice(5).trim()}</p>
        <p>{t('goalConfirm')}</p>
        <label>{t('goalCap')} <input type="number" min="1" step="1" value={cap}
          onChange={(event) => setCap(event.target.value)} /></label>
      </Modal>}
      {dragging ? <DragMask /> : null}
    </div>
  )
}
