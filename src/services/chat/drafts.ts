import { create } from 'zustand'
import type { TranslationMessage } from '../../i18n/index.js'
import { createId } from '../../utils/id.js'
import {
  cancelUpload,
  isImage,
  resolveMimeType,
  uploadAttachment,
  validateFiles,
  type UploadTask,
} from '../attachments.js'
import type { FileAttachment } from './types.js'

export type DraftAttachment = {
  /** 本地标识，也是 IndexedDB 原件与上传任务的 key */
  id: string
  file: File
  isImage: boolean
}

type FilePolicy = import('../agentSettings.js').FilePolicy
type Draft = { filePolicy?: FilePolicy; text: string; attachments: DraftAttachment[] }

export const EMPTY_DRAFT: Draft = { text: '', attachments: [] }

/** 草稿只保存在本次页面的内存中；新对话草稿按工作区分开。 */
export const useDrafts = create<{ drafts: Map<string, Draft> }>(() => ({
  drafts: new Map(),
}))

const sessionDraftId = (sessionId: string) => `session:${sessionId}`

export const getDraftId = (sessionId: string | null, workspaceId: string) =>
  sessionId === null ? `workspace:${workspaceId}` : sessionDraftId(sessionId)

export const getDraft = (draftId: string): Draft =>
  useDrafts.getState().drafts.get(draftId) ?? EMPTY_DRAFT

const updateDraft = (draftId: string, update: (draft: Draft) => Draft) =>
  useDrafts.setState((state) => {
    const draft = update(state.drafts.get(draftId) ?? EMPTY_DRAFT)
    const drafts = new Map(state.drafts)
    if (draft.filePolicy || draft.text || draft.attachments.length > 0) {
      drafts.set(draftId, draft)
    } else {
      drafts.delete(draftId)
    }
    return { drafts }
  })

export const setDraftPolicy = (draftId: string, filePolicy: FilePolicy) =>
  updateDraft(draftId, (draft) => ({ ...draft, filePolicy }))

export const setDraftText = (draftId: string, text: string) =>
  updateDraft(draftId, (draft) => ({ ...draft, text }))

/** Moving an unsent conversation keeps its upload tasks attached to the same file IDs. */
export const moveWorkspaceDraft = (fromWorkspace: string, toWorkspace: string) => {
  if (fromWorkspace === toWorkspace) {
    return null
  }
  const from = getDraftId(null, fromWorkspace)
  const to = getDraftId(null, toWorkspace)
  const source = getDraft(from)
  if (source === EMPTY_DRAFT) {
    return null
  }
  const destination = getDraft(to)
  const error = source.attachments.length
    ? validateFiles(source.attachments.map(({ file }) => file), destination.attachments.length)
    : null
  if (error) {
    return error
  }
  useDrafts.setState(({ drafts }) => {
    const updated = new Map(drafts)
    updated.set(to, {
      filePolicy: source.filePolicy ?? destination.filePolicy,
      text: [destination.text, source.text].filter(Boolean).join('\n\n'),
      attachments: [...destination.attachments, ...source.attachments],
    })
    updated.delete(from)
    return { drafts: updated }
  })
  return null
}

const upload = (attachment: DraftAttachment, apiKey: string) => {
  // 上传任务负责记录错误，输入框的附件卡片展示失败及重试入口。
  void uploadAttachment(
    apiKey,
    attachment.id,
    attachment.file,
    attachment.file.name,
    attachment.isImage
  ).catch(() => {})
}

/** 整批校验通过后才加入草稿并开始上传。 */
export const addDraftFiles = (
  draftId: string,
  files: File[],
  apiKey: string
): TranslationMessage | null => {
  if (files.length === 0) {
    return null
  }
  const error = validateFiles(files, getDraft(draftId).attachments.length)
  if (error) {
    return error
  }
  const added = files.map(
    (file): DraftAttachment => ({
      id: createId(),
      file,
      isImage: isImage(resolveMimeType(file)),
    })
  )
  updateDraft(draftId, (draft) => ({ ...draft, attachments: [...draft.attachments, ...added] }))
  added.forEach((attachment) => upload(attachment, apiKey))
  return null
}

export const retryDraftAttachment = (draftId: string, attachmentId: string, apiKey: string) => {
  const attachment = getDraft(draftId).attachments.find((item) => item.id === attachmentId)
  if (attachment) {
    upload(attachment, apiKey)
  }
}

/** 发送按钮和实际提交共用规则：有内容，且全部附件已上传成功。 */
export const prepareDraftMessage = (draft: Draft, tasks: Record<string, UploadTask>) => {
  const text = draft.text.trim()
  if (!text && draft.attachments.length === 0) {
    return null
  }
  const files: (FileAttachment & { serverId: string; blob: Blob })[] = []
  for (const attachment of draft.attachments) {
    const task = tasks[attachment.id]
    if (task?.status !== 'done' || !task.serverId) {
      return null
    }
    files.push({
      id: attachment.id,
      serverId: task.serverId,
      name: attachment.file.name,
      size: attachment.file.size,
      isImage: attachment.isImage,
      mimeType: resolveMimeType(attachment.file),
      blob: attachment.file,
    })
  }
  return { text, files }
}

export const removeDraftAttachment = (draftId: string, attachmentId: string) => {
  const attachment = getDraft(draftId).attachments.find((item) => item.id === attachmentId)
  if (!attachment) {
    return
  }
  cancelUpload(attachment.id)
  updateDraft(draftId, (draft) => ({
    ...draft,
    attachments: draft.attachments.filter((item) => item.id !== attachmentId),
  }))
}

/** 发送成功后原件与 serverId 已交给会话，保留上传完成态。 */
export const clearSentDraft = (draftId: string) => {
  updateDraft(draftId, () => EMPTY_DRAFT)
}

/** 删除会话或替换历史成功后，释放尚未发送的草稿及上传任务。 */
export const clearSessionDraft = (sessionId: string) => {
  const draftId = sessionDraftId(sessionId)
  getDraft(draftId).attachments.forEach((attachment) => cancelUpload(attachment.id))
  updateDraft(draftId, () => EMPTY_DRAFT)
}

export const clearAllDrafts = () => {
  for (const draft of useDrafts.getState().drafts.values()) {
    draft.attachments.forEach((attachment) => cancelUpload(attachment.id))
  }
  useDrafts.setState({ drafts: new Map() })
}
