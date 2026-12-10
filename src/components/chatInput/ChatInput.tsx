import clsx from 'clsx'
import { memo, useCallback, useEffect, useRef } from 'react'
import {
  IconPaperclipOutline16,
  IconSendOutline16,
  IconStopFill16,
} from '../base/icons.js'
import { isAndroidApp } from '../../services/android/bridge.js'
import { useWorkspaceSettings } from '../../services/workspaceSettings.js'
import {
  resolveModel,
  supportsDeepSeekChatExtras,
  supportsDeepSeekSpeech,
  useModelSettings,
} from '../../services/modelSettings.js'
import { useIsMobile } from '../../app/viewport.js'
import {
  compactSession,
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
  setDraftText,
  useDrafts,
} from '../../services/chat/drafts.js'
import { stopReadAloud } from '../../services/speech/readAloud.js'
import { IconButton } from '../base/IconButton.js'
import { ensureApiKey } from '../settings/settingsDialogState.js'
import { DragMask, useFileDrop } from './DragMask.js'
import { showToast } from '../base/toastState.js'
import { ACCEPT, useUploads } from '../../services/attachments.js'
import { DraftAttachments } from './DraftAttachments.js'
import { useVoiceInput } from './useVoiceInput.js'
import { VoiceButton } from './VoiceButton.js'
import { Spectrum } from './Spectrum.js'
import { ModelPicker } from './ModelPicker.js'
import { useTranslate } from '../../i18n/index.js'
import styles from './ChatInput.module.css'

const TEXT_FILE_TYPES = 'text/*,.txt,.md,.csv,.json,.jsonl,.xml,.yaml,.yml,.log,.ts,.tsx,.js,.java,.kt,.py'
const MAX_DRAFT_FILE_BYTES = 128 * 1024

/** 输入框与模型、附件、语音、发送和停止入口。 */
export const ChatInput = memo(function ChatInput({ sessionId }: { sessionId: string | null }) {
  const draftId = useWorkspaceSettings((state) => getDraftId(sessionId, state.activeId))
  // 切换目标时释放录音、转写和 DOM 状态；文字与附件由草稿服务保留。
  return <Input key={draftId} sessionId={sessionId} draftId={draftId} />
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
  const supportsChatExtras = useModelSettings((state) => {
    const { provider, model } = resolveModel(state, selection)
    return supportsDeepSeekChatExtras(provider, model.id)
  })
  const supportsSpeech = useModelSettings((state) =>
    supportsDeepSeekSpeech(resolveModel(state, selection).provider)
  )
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

  /** 转写结果插入到光标处，并把光标移到插入内容之后 */
  const voice = useVoiceInput(sessionId, (transcript) => {
    const textarea = textareaRef.current
    const current = getDraft(draftId).text
    const start = textarea?.selectionStart ?? current.length
    const end = textarea?.selectionEnd ?? current.length
    setText(current.slice(0, start) + transcript + current.slice(end))
    requestAnimationFrame(() => {
      textarea?.focus({ preventScroll: true })
      textarea?.setSelectionRange(start + transcript.length, start + transcript.length)
    })
  })

  // 欢迎页导入后会话 ID 不变，不能依赖卸载取消语音；订阅开始事件也覆盖快速完成的导入。
  const cancelVoice = voice.cancel
  useEffect(
    () =>
      useChatStore.subscribe((state, previous) => {
        if (state.importingHistory && !previous.importingHistory) {
          cancelVoice()
        }
      }),
    [cancelVoice]
  )

  // 移动端录音时用频谱替代输入框内容
  const recording = voice.status === 'recording'

  // 排队、上传中或上传失败的附件都留在输入框，全部上传成功后才能发送
  const canSend = !importingHistory && !streaming && voice.status === 'idle' && draftReady

  const send = () => {
    const prepared = prepareDraftMessage(getDraft(draftId), useUploads.getState().tasks)
    if (useChatStore.getState().importingHistory || voice.status !== 'idle' || !prepared) {
      return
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
    if (!ensureApiKey(sessionId) || !sendMessage(sessionId)) {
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
      <DraftAttachments items={attachments} onRetry={retryFile} onRemove={removeFile} />
      <div className={styles.textareaWrapper}>
        <textarea
          ref={textareaRef}
          className={clsx(styles.textarea, recording && isMobile && styles.textareaHidden)}
          placeholder={t('chatInputPlaceholderChat')}
          rows={2}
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
          onKeyDown={(event) => {
            if (event.key === 'Enter' && !event.shiftKey && !event.nativeEvent.isComposing) {
              event.preventDefault()
              send()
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
        {recording && isMobile ? <Spectrum getAnalyser={voice.getAnalyser} /> : null}
        <div className={styles.mirror} aria-hidden>
          {`${text}\n`}
        </div>
      </div>
      <div className={styles.functionRow}>
        <div className={styles.toggles}>
          <ModelPicker sessionId={sessionId} />
        </div>
        <div className={styles.right}>
          <VoiceButton
            status={voice.status}
            disabled={!voice.available || (!supportsSpeech && voice.status === 'idle')}
            seconds={voice.seconds}
            onClick={() => {
              if (
                voice.status !== 'idle' ||
                (!useChatStore.getState().importingHistory && ensureApiKey(sessionId))
              ) {
                void voice.toggle()
              }
            }}
          />
          <IconButton
            size="m"
            tone="primary"
            icon={<IconPaperclipOutline16 />}
            tooltip={t(supportsChatExtras ? 'uploadFile' : 'workspaceOpenTextFile')}
            disabled={importingHistory || (!isAndroidApp && !supportsChatExtras)}
            onClick={() => {
              if (!supportsChatExtras || ensureApiKey(sessionId)) {
                fileInputRef.current?.click()
              }
            }}
          />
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
              onClick={send}
            >
              <IconSendOutline16 />
            </button>
          )}
        </div>
      </div>
      {dragging ? <DragMask /> : null}
    </div>
  )
}
