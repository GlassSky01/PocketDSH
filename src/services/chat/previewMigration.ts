import type { Session, UserMessage } from './types.js'

type PreviewSession = {
  id: string
  title: string
  messages: { text: string; attachments: string[] }[]
}

const isPreviewSession = (value: unknown): value is PreviewSession => {
  if (typeof value !== 'object' || value === null) {
    return false
  }
  const { id, title, messages } = value as Partial<PreviewSession>
  return (
    typeof id === 'string' &&
    typeof title === 'string' &&
    Array.isArray(messages) &&
    messages.every(
      (message) =>
        message &&
        typeof message.text === 'string' &&
        Array.isArray(message.attachments) &&
        message.attachments.every((name) => typeof name === 'string')
    )
  )
}

export const readPreviewSessions = (): Session[] => {
  try {
    const preview = JSON.parse(localStorage.getItem('pocket-dsh.preview.v1') ?? 'null') as {
      sessions?: unknown
    } | null
    if (!Array.isArray(preview?.sessions)) {
      return []
    }

    return preview.sessions.filter(isPreviewSession).map((session) => {
      const id = `preview-${session.id}`
      const createdAt = Number(session.id.split('-')[0]) || Date.now()
      const messages = session.messages.map(
        ({ text, attachments }, index): UserMessage => ({
          id: `${id}-message-${index}`,
          role: 'user',
          content: text,
          createdAt: createdAt + index,
          // The old preview only recorded names and never stored the file contents.
          files: attachments.map((name, fileIndex) => ({
            id: `${id}-file-${index}-${fileIndex}`,
            name,
            serverId: null,
            size: 0,
            isImage: false,
            mimeType: '',
          })),
        })
      )
      return { id, title: session.title, createdAt, updatedAt: createdAt + messages.length, messages }
    })
  } catch {
    return []
  }
}
