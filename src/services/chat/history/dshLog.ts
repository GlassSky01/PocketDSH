import type { AssistantMessage, Message, ReplyBlock, Session, UserMessage } from '../types.js'
import { readDshAttachment } from './dshAttachment.js'
import { fail } from './errors.js'

type ObjectValue = Record<string, unknown>
type ToolCall = { name: string; args: ObjectValue; index: number }
const object = (value: unknown): ObjectValue =>
  value !== null && typeof value === 'object' && !Array.isArray(value) ? (value as ObjectValue) : {}
const list = (value: unknown): unknown[] => (Array.isArray(value) ? value : [])
const text = (value: unknown) => (typeof value === 'string' ? value : '')
const time = (value: unknown): value is number =>
  typeof value === 'number' && Number.isSafeInteger(value) && value >= 0 && value <= 8.64e15
const webUrl = (value: unknown) => {
  try {
    const url = new URL(text(value))
    return (url.protocol === 'https:' || url.protocol === 'http:') && !url.username && !url.password
      ? url.href
      : ''
  } catch {
    return ''
  }
}

const parseEvent = (line: string) => {
  try {
    return object(JSON.parse(line))
  } catch {
    return fail('dshImportInvalid')
  }
}

const parseToolArgs = (value: unknown) => {
  try {
    return typeof value === 'string' ? object(JSON.parse(value)) : object(value)
  } catch {
    return {}
  }
}

const webBlocks = (call: ToolCall, result: ObjectValue): ReplyBlock[] => {
  const id = 'dsh-web-' + call.index
  const meta = object(result.meta)
  const failed = object(result.message).isError === true
  if (call.name === 'web_search') {
    const queries = [...list(call.args.queries).map(text), text(call.args.query)].filter(Boolean)
    if (!queries.length) {
      return []
    }
    return [
      {
        type: 'server_tool_use',
        id,
        name: 'deepseek_web_search',
        kind: 'search',
        caller: { type: 'direct' },
        input: { action: 'search', queries },
      },
      {
        type: 'web_search_tool_result',
        tool_use_id: id,
        kind: 'search',
        content: failed
          ? [{ type: 'web_search_tool_result_error', error_code: 'unavailable' }]
          : list(meta.sources).flatMap((entry) => {
              const source = object(entry)
              const url = webUrl(source.url)
              return url
                ? [
                    {
                      type: 'web_search_result',
                      url,
                      title: text(source.title),
                      snippet: text(source.snippet),
                      encrypted_content: '',
                      site_icon: null,
                      site_name: null,
                      page_age: text(source.publishedAt) || null,
                    },
                  ]
                : []
            }),
      },
    ]
  }
  const url = webUrl(meta.url) || webUrl(call.args.url)
  if (call.name === 'web_fetch' && url) {
    return [
      {
        type: 'server_tool_use',
        id,
        name: 'deepseek_web_search',
        kind: 'deep_search',
        caller: { type: 'direct' },
        input: { action: 'open_page', url },
      },
      {
        type: 'web_fetch_tool_result',
        tool_use_id: id,
        kind: 'deep_search',
        content: failed
          ? { type: 'web_fetch_tool_result_error', error_code: 'unavailable' }
          : {
              type: 'web_fetch_result',
              url,
              published_at: null,
              content: {
                type: 'document',
                title: text(meta.title) || null,
                source: { type: 'text', media_type: 'text/plain', data: '' },
              },
            },
      },
    ]
  }
  return []
}

/** 把主会话日志里真实追加的消息转换成 PocketDSH 的线性历史。 */
export const readDshLog = (jsonl: string) => {
  const lines = jsonl.trim().split(/\r?\n/)
  const header = parseEvent(lines[0])
  if (header.type !== 'session' || !text(header.id) || !time(header.createdAt)) {
    return fail('dshImportInvalid')
  }
  if (header.version !== 4) {
    return fail('dshImportVersion')
  }
  const createdAt = header.createdAt
  let updatedAt = createdAt
  let title = ''
  let skippedTools = 0
  let user: UserMessage | undefined
  let reply: AssistantMessage | undefined
  let turnStartedAt: number | undefined
  let assistantStep: number | undefined
  let stepStarts: number[] = []
  let stepHasToolCall = false
  let seq = -1
  const messages: Message[] = []
  const attachmentPaths = new Map<string, ReturnType<typeof readDshAttachment> & object>()
  const attachmentIds = new Map<string, string>()
  const calls = new Map<string, ToolCall>()
  const beginAssistantStep = (step?: number) => {
    if (step !== undefined && step === assistantStep) {
      return
    }
    assistantStep = step
    stepStarts.push(reply?.blocks.length ?? 0)
    stepHasToolCall = false
  }
  const finish = (reason?: string, endedAt?: number) => {
    if (user) {
      messages.push(user)
      if (reply) {
        reply.status = reason === 'completed' ? 'done' : reason === 'error' ? 'error' : 'stopped'
        reply.completedAt = endedAt
        reply.assistantStepStarts = stepStarts
        if (stepHasToolCall) {
          reply.stopReason = 'tool_use'
        }
        if (turnStartedAt !== undefined && endedAt !== undefined) {
          reply.durationMs = Math.max(0, endedAt - turnStartedAt)
        }
        messages.push(reply)
      } else {
        // A DSH turn may end before it produces any assistant block.
        messages.push({
          id: user.id + '-unfinished',
          role: 'assistant',
          model: null,
          createdAt: user.createdAt,
          prefix: false,
          blocks: [],
          status: reason === 'error' ? 'error' : 'stopped',
        })
      }
    }
    skippedTools += calls.size
    user = undefined
    reply = undefined
    turnStartedAt = undefined
    assistantStep = undefined
    stepStarts = []
    stepHasToolCall = false
    calls.clear()
  }
  for (const line of lines.slice(1)) {
    const event = parseEvent(line)
    if (
      typeof event.type !== 'string' ||
      !Number.isSafeInteger(event.seq) ||
      (event.seq as number) <= seq ||
      !time(event.time)
    ) {
      return fail('dshImportInvalid')
    }
    seq = event.seq as number
    const data = object(event.data)
    const step = typeof data.step === 'number' && Number.isSafeInteger(data.step) ? data.step : undefined
    if (event.type === 'turn/start') {
      finish()
      turnStartedAt = event.time
    } else if (event.type === 'turn/end') {
      finish(text(object(data.reason).kind), event.time)
    } else if (event.type === 'step/start') {
      beginAssistantStep(step)
    } else if (event.type === 'session/title') {
      title = text(data.title).trim()
    } else if (
      event.type === 'user/message' &&
      event.surfaceOp === 'append' &&
      object(data.source).kind === 'user'
    ) {
      if (reply) {
        finish()
      }
      user ??= {
        id: 'dsh-user-' + seq,
        role: 'user',
        content: '',
        files: [],
        createdAt: event.time,
      }
      const parts = list(data.content).map(object)
      user.content = [
        user.content,
        ...parts.filter((block) => block.type === 'text').map((block) => text(block.text)),
      ]
        .filter(Boolean)
        .join('\n')
      for (const block of parts) {
        const attachment = readDshAttachment(block)
        if (!attachment) {
          continue
        }
        let id = attachmentIds.get(attachment.path)
        if (!id) {
          id = 'attachment-' + attachmentIds.size
          attachmentIds.set(attachment.path, id)
          attachmentPaths.set(id, attachment)
        }
        user.files.push({
          id,
          serverId: null,
          name: attachment.name,
          size: attachment.size,
          isImage: attachment.isImage,
          mimeType: '',
        })
      }
    } else if (user && event.type === 'assistant/message' && event.surfaceOp === 'append') {
      beginAssistantStep(step)
      const blocks = list(object(data.message).content).map(object)
      reply ??= {
        id: 'dsh-assistant-' + seq,
        role: 'assistant',
        model: null,
        createdAt: event.time,
        prefix: false,
        blocks: [],
        status: 'stopped',
      }
      for (const block of blocks) {
        const value = text(block.text)
        if (block.type === 'text' && value) {
          reply.blocks.push({ type: 'text', text: value })
        } else if (block.type === 'reasoning' && value) {
          reply.blocks.push({ type: 'thinking', thinking: value })
        } else if (block.type === 'tool-call') {
          stepHasToolCall = true
        }
      }
    } else if (user && event.type === 'tool/call') {
      if (step !== undefined) {
        beginAssistantStep(step)
      }
      stepHasToolCall = true
      if (reply && (data.name === 'web_search' || data.name === 'web_fetch') && text(data.callId)) {
        calls.set(text(data.callId), {
          name: data.name,
          args: parseToolArgs(data.arguments),
          index: seq,
        })
      } else {
        skippedTools++
      }
    } else if (reply && event.type === 'tool/result' && event.surfaceOp === 'append') {
      const id = text(object(data.message).toolCallId)
      const call = calls.get(id)
      if (call) {
        const blocks = webBlocks(call, data)
        if (!blocks.length) {
          skippedTools++
        }
        reply.blocks.push(...blocks)
        calls.delete(id)
      }
    } else {
      continue
    }
    updatedAt = Math.max(updatedAt, event.time)
  }
  finish()
  if (!messages.some((message) => message.role === 'user')) {
    return fail('dshImportEmpty')
  }
  const session: Omit<Session, 'id'> = { title, createdAt, updatedAt, messages }
  return { sourceId: text(header.id), session, attachmentPaths, skippedTools }
}
