import type { AssistantMessage, Message, ReplyBlock, Session, UserMessage } from '../types.js'
import type { MessageUsage, StepMetrics } from '../../api/types.js'
import { textTokens } from '../contextCompaction.js'
import { addUsage, promptTokens } from '../tokenUsage.js'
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
const count = (value: unknown) => time(value) ? value : undefined

const readStepUsage = (data: ObjectValue): MessageUsage | undefined => {
  const direct = data.usage
  const streamUsage = () => {
    for (const part of list(data.stream).map(object).reverse()) {
      const chunk = object(part.chunk)
      if (chunk.type === 'usage') {
        return chunk.usage
      }
    }
    return undefined
  }
  const usage = object(direct ?? streamUsage())
  const input = count(usage.inputTokens)
  const output = count(usage.outputTokens)
  if (input === undefined || output === undefined) {
    return undefined
  }
  return {
    input_tokens: input,
    output_tokens: output,
    cache_read_input_tokens: count(usage.cacheReadTokens) ?? 0,
    cache_creation_input_tokens: count(usage.cacheWriteTokens) ?? 0,
  }
}

const firstTokenTime = (stream: unknown) => {
  for (const part of list(stream).map(object)) {
    if (part.type === 'text-chunks' || part.type === 'reasoning-chunks' || part.type === 'tool-call-chunks') {
      if (time(part.time0)) {
        return part.time0
      }
    }
    const chunk = object(part.chunk)
    if (time(part.time) && ((chunk.type === 'text-delta' || chunk.type === 'reasoning-delta') && text(chunk.text) ||
      chunk.type === 'tool-call-delta' && (text(chunk.argumentsDelta) || text(chunk.name)))) {
      return part.time
    }
  }
  return undefined
}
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

const toolOutput = (message: ObjectValue) => {
  const content = list(message.content).map(object)
  return content.every((block) => block.type === 'text')
    ? content.map((block) => text(block.text)).join('\n')
    : JSON.stringify(content.map((block) => block.type === 'image' || block.type === 'document'
      ? { type: block.type, omitted: 'Binary data' } : block))
}

const resultCallId = (message: ObjectValue) => text(object(message.source).callId) || text(message.toolCallId)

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

/** 只还原实际追加的历史消息。子会话中父 Agent 的委派也构成一轮输入。 */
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
  const parentSource = header.origin === 'subagent' ? text(header.parentSession) : ''
  let label = ''
  let updatedAt = createdAt
  let title = ''
  let skippedTools = 0
  let user: UserMessage | undefined
  let reply: AssistantMessage | undefined
  let turnStartedAt: number | undefined
  let stepStartedAt: number | undefined
  let contextWindow: number | undefined
  let systemTokens: number | undefined
  let toolTokens: number | undefined
  let pendingContext: NonNullable<AssistantMessage['agentContext']> = []
  let injections: NonNullable<AssistantMessage['contextInjections']> = []
  let contextEventAt: number | undefined
  let toolResults: NonNullable<AssistantMessage['toolResults']> = []
  let turnToolMs = 0
  let attemptUsage: MessageUsage | undefined
  let assistantStep: number | undefined
  let stepStarts: number[] = []
  let stepHasToolCall = false
  let seq = -1
  const messages: Message[] = []
  const attachmentPaths = new Map<string, ReturnType<typeof readDshAttachment> & object>()
  const attachmentIds = new Map<string, string>()
  const calls = new Map<string, ToolCall>()
  const resultNodes = new Map<number, NonNullable<AssistantMessage['toolResults']>[number]>()
  const toolStarts = new Map<string, number>()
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
        reply.usage = addUsage(reply.usage, attemptUsage)
        reply.toolMs = turnToolMs
        if (pendingContext.length) {reply.agentContext = pendingContext}
        if (injections.length) {reply.contextInjections = injections}
        reply.contextEventAt = contextEventAt
        if (toolResults.length) {reply.toolResults = toolResults}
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
          usage: attemptUsage,
          agentContext: pendingContext.length ? pendingContext : undefined,
          contextInjections: injections.length ? injections : undefined,
          contextEventAt,
          toolResults: toolResults.length ? toolResults : undefined,
        })
      }
    }
    skippedTools += calls.size
    if (user) {pendingContext = []}
    if (user) {injections = []}
    contextEventAt = undefined
    toolResults = []
    user = undefined
    reply = undefined
    turnStartedAt = undefined
    stepStartedAt = undefined
    turnToolMs = 0
    attemptUsage = undefined
    assistantStep = undefined
    stepStarts = []
    stepHasToolCall = false
    calls.clear()
    toolStarts.clear()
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
      stepStartedAt = event.time
    } else if (event.type === 'request/context') {
      contextWindow = count(data.contextWindow) || undefined
    } else if (event.type === 'system/message') {
      const prompt = list(object(data.message).content).map((block) => text(object(block).text)).join('\n')
      systemTokens = textTokens(prompt)
      if (prompt) {pendingContext.push({ source: 'DSH system prompt (historical)', text: prompt })}
    } else if (event.type === 'request/header') {
      const tools = list(object(data.header).tools)
      toolTokens = tools.length ? textTokens(JSON.stringify(tools)) : 0
    } else if (user && event.type === 'assistant/attempt') {
      attemptUsage = addUsage(attemptUsage, readStepUsage(data))
    } else if (event.type === 'subagent/descriptor' && parentSource && !label) {
      label = text(data.label).trim().slice(0, 160)
    } else if (event.type === 'session/title') {
      title = text(data.title).trim()
    } else if (
      event.type === 'user/message' &&
      event.surfaceOp === 'append' &&
      (object(data.source).kind === 'user' ||
        (parentSource && object(data.source).kind === 'agent-message' && !reply))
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
    } else if (event.type === 'user/message' && event.surfaceOp === 'append') {
      const source = object(data.source)
      const kind = text(source.kind)
      if (kind === 'runtime-context') {
        delete source.platform
      }
      const parts = list(data.content).map(object)
      const content = parts.map((block) => text(block.text)).filter(Boolean).join('\n')
      if (kind && (parts.length || source.form)) {
        const clockStep = kind === 'time-context' && content
          ? Number(/^Time sampled while preparing turn \d+, step (\d+):/.exec(content)?.[1] ?? step ?? 1) : undefined
        injections.push({ id: 'dsh-context-' + seq, at: event.time, beforeBlock: reply?.blocks.length ?? 0,
          text: content, source: { ...source, kind,
            ...(parts.some(({ type }) => type !== 'text') ? { blocks: parts.filter(({ type }) => type !== 'text') } : {}) },
          clockStep })
        if (!clockStep && content) {pendingContext.push({ source: kind, text: content })}
        contextEventAt = event.time
      }
    } else if (user && event.type === 'assistant/message' && event.surfaceOp === 'append') {
      contextEventAt = event.time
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
      const usage = readStepUsage(data)
      const firstTokenAt = firstTokenTime(data.stream)
      const metrics: StepMetrics = {
        llmMs: stepStartedAt === undefined ? undefined : Math.max(0, event.time - stepStartedAt),
        ttftMs: stepStartedAt === undefined || firstTokenAt === undefined
          ? undefined : Math.max(0, firstTokenAt - stepStartedAt),
        decodeMs: firstTokenAt === undefined ? undefined : Math.max(0, event.time - firstTokenAt),
        promptTokens: usage ? promptTokens(usage) : undefined,
        outputTokens: usage?.output_tokens,
      }
      reply.stepMetrics ??= []
      reply.stepMetrics.push(metrics)
      reply.usage = addUsage(reply.usage, usage)
      if (usage && contextWindow) {
        reply.contextSample = {
          window: contextWindow,
          systemTokens,
          toolTokens,
        }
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
      if (text(data.callId)) {
        toolStarts.set(text(data.callId), event.time)
      }
      if (text(data.name) && text(data.callId)) {
        calls.set(text(data.callId), {
          name: text(data.name),
          args: parseToolArgs(data.arguments),
          index: seq,
        })
      } else {
        skippedTools++
      }
    } else if (user && event.type === 'tool/result' && event.surfaceOp === 'append') {
      contextEventAt = event.time
      const message = object(data.message)
      const id = resultCallId(message)
      const started = toolStarts.get(id)
      if (started !== undefined) {
        turnToolMs += Math.max(0, event.time - started)
        toolStarts.delete(id)
      }
      const call = calls.get(id)
      if (call) {
        const web = webBlocks(call, data)
        const activityId = reply && !web.length ? 'dsh-tool-' + call.index : undefined
        const result = { id, activityId, name: call.name, input: JSON.stringify(call.args),
          output: toolOutput(message), isError: message.isError === true }
        toolResults.push(result)
        resultNodes.set(seq, result)
        if (reply) {
          if (activityId) {
            reply.blocks.push({ type: 'pocketdsh_tool', id: activityId, name: call.name,
              status: result.isError ? 'failed' : 'done',
              durationMs: started === undefined ? undefined : Math.max(0, event.time - started) })
          } else {
            reply.blocks.push(...web)
          }
        }
        calls.delete(id)
      }
    } else if (event.type === 'tool/result' && object(event.surfaceOp).op === 'replace') {
      const { startSeq, endSeq } = object(event.surfaceOp)
      const result = startSeq === endSeq ? resultNodes.get(Number(startSeq)) : undefined
      const message = object(data.message)
      if (result && result.id === resultCallId(message)) {
        result.output = toolOutput(message)
        resultNodes.delete(Number(startSeq))
        resultNodes.set(seq, result)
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
  const session: Omit<Session, 'id'> = { title: title || label, createdAt, updatedAt, messages }
  return { sourceId: text(header.id), parentSource, label, session, attachmentPaths, skippedTools }
}
