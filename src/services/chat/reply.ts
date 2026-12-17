import type {
  AssistantBlockParam,
  ContextInjection,
  FileBlockParam,
  MessageParam,
  MessageStreamEvent,
  MessageUsage,
  OutputBlockStart,
  TextBlockParam,
  WorkspaceInstructionState,
} from '../api/types.js'
import type {
  AssistantMessage,
  FileAttachment,
  Message,
  ReplyBlock,
  ReplyStatus,
  UserMessage,
} from './types.js'
import { renderAgentHistory, replayTools, replaysContext } from './agentContext.js'

/**
 * 文件按 Files API 的 file_id（附件的 serverId）引用：图片用 image 块，其余用 document 块。
 * 发送前 streamReply 会先补齐 serverId；仍为 null 的是本地没有原件的附件，不进入请求。
 */
const toFileBlocks = (files: FileAttachment[]): FileBlockParam[] =>
  files.flatMap(({ serverId, isImage }) =>
    serverId
      ? [
          {
            type: isImage ? 'image' : 'document',
            source: { type: 'file', file_id: serverId },
          },
        ]
      : []
  )

const toReplyBlock = (block: OutputBlockStart, now: number): ReplyBlock | null => {
  switch (block.type) {
    case 'text':
      return { type: 'text', text: block.text, citations: block.citations ?? [] }
    case 'thinking':
      return {
        type: 'thinking',
        thinking: block.thinking,
        signature: block.signature,
        startedAt: now,
      }
    case 'server_tool_use':
    case 'web_search_tool_result':
    case 'web_fetch_tool_result':
      return block
    default:
      return null
  }
}

const updateBlock = (
  reply: AssistantMessage,
  index: number,
  update: (block: ReplyBlock) => ReplyBlock
): AssistantMessage => {
  const block = reply.blocks[index]
  if (!block) {
    return reply
  }
  const blocks = [...reply.blocks]
  blocks[index] = update(block)
  return { ...reply, blocks }
}

const mergeUsage = (previous: MessageUsage | undefined, report: Partial<MessageUsage> | undefined) =>
  report ? {
    input_tokens: 0,
    cache_creation_input_tokens: 0,
    cache_read_input_tokens: 0,
    output_tokens: 0,
    ...previous,
    ...report,
  } : previous

/**
 * 把一个流式事件合并进回复：只追加可识别的内容块，用本次请求的临时索引映射处理增量。
 * 跳过的块不占位；续写直接追加到已有内容之后，message_delta 更新结束原因与累计用量。
 */
export const applyEvent = (
  reply: AssistantMessage,
  event: MessageStreamEvent,
  now: number,
  blockIndexes: Map<number, number>
): AssistantMessage => {
  const next: AssistantMessage =
    reply.status === 'streaming' ? reply : { ...reply, status: 'streaming' }
  switch (event.type) {
    case 'message_start':
      return { ...next, usage: mergeUsage(undefined, event.message.usage) }
    case 'pocketdsh_step':
      return { ...next, stepMetrics: [...(next.stepMetrics ?? []), event.metrics] }
    case 'pocketdsh_instructions':
      return {
        ...next,
        workspaceInstructions: event.state,
        instructionNotes: event.note && !next.instructionNotes?.some(({ id }) => id === event.note?.id)
          ? [...(next.instructionNotes ?? []), event.note] : next.instructionNotes,
      }
    case 'pocketdsh_context':
      return next.contextInjections?.some(({ id }) => id === event.context.id) ? next : {
        ...next, contextInjections: [...(next.contextInjections ?? []), { ...event.context, beforeBlock: next.blocks.length }],
      }
    case 'pocketdsh_result':
      return { ...next, contextEventAt: now, toolResults: [...(next.toolResults ?? []), event.result] }
    case 'pocketdsh_tool': {
      const index = next.blocks.findIndex((block) => block.type === event.type && block.id === event.id)
      return index < 0
        ? { ...next, prefix: false, blocks: [...next.blocks, event] }
        : updateBlock(next, index, () => event)
    }
    case 'content_block_start': {
      blockIndexes.delete(event.index)
      const block = toReplyBlock(event.content_block, now)
      if (!block) {
        // 客户端工具内容不保存；未完成的工具往返也不能作为续写前缀。
        return event.content_block.type === 'tool_use' ? { ...next, prefix: false } : next
      }
      blockIndexes.set(event.index, next.blocks.length)
      return { ...next, blocks: [...next.blocks, block] }
    }
    case 'content_block_delta': {
      const index = blockIndexes.get(event.index)
      if (index === undefined) {
        return next
      }
      const { delta } = event
      return updateBlock(next, index, (block) => {
        if (block.type === 'text' && delta.type === 'text_delta') {
          return { ...block, text: block.text + delta.text }
        }
        if (block.type === 'thinking' && delta.type === 'thinking_delta') {
          return { ...block, thinking: block.thinking + delta.thinking }
        }
        if (block.type === 'thinking' && delta.type === 'signature_delta') {
          return { ...block, signature: (block.signature ?? '') + delta.signature }
        }
        if (block.type === 'text' && delta.type === 'citations_delta') {
          return { ...block, citations: [...(block.citations ?? []), delta.citation] }
        }
        return block
      })
    }
    case 'content_block_stop': {
      const index = blockIndexes.get(event.index)
      if (index === undefined) {
        return next
      }
      blockIndexes.delete(event.index)
      return updateBlock(next, index, (block) =>
        block.type === 'thinking' && block.startedAt !== undefined && block.endedAt === undefined
          ? { ...block, endedAt: now }
          : block
      )
    }
    case 'message_delta':
      return {
        ...next,
        stopReason: event.delta.stop_reason,
        stopDetails: event.delta.stop_details,
        usage: mergeUsage(next.usage, event.usage),
      }
    default:
      return next
  }
}

/**
 * 回复结束：未结束的思考块以当前时间收尾。
 * 安全拒绝（stop_reason: refusal）时已下发的思考与正文不能撤回，按协议要求由客户端丢弃，只保留工具块。
 */
export const settleReply = (
  reply: AssistantMessage,
  status: Extract<ReplyStatus, 'done' | 'stopped' | 'error'>,
  now: number,
  error?: AssistantMessage['error']
): AssistantMessage => ({
  ...reply,
  checkpoint: undefined,
  status,
  error,
  completedAt: status === 'done' ? now : undefined,
  contextEventAt: status === 'done' && reply.blocks.length > 0 ? now : reply.contextEventAt,
  blocks: reply.blocks.flatMap((block): ReplyBlock[] => {
    if (reply.stopReason === 'refusal' && (block.type === 'thinking' || block.type === 'text')) {
      return []
    }
    return block.type === 'thinking' && block.startedAt !== undefined && block.endedAt === undefined
      ? [{ ...block, endedAt: now }]
      : [block]
  }),
})

/** 回复里所有文本块拼起来，用于复制与判断是否有回答 */
export const getReplyText = (reply: AssistantMessage) =>
  reply.blocks.map((block) => (block.type === 'text' ? block.text : '')).join('')

/**
 * 只有正常达到输出上限或被停止的回复可续写，报错回复不能续写。
 * 末条限制由调用方判断，拒绝和客户端工具调用不能续写。
 * 本轮含服务端工具调用或结果（含 READ_LINK 和孤立结果块）的回复不能续写。
 * 服务端模板提示不能作为续写前缀。
 */
export const canContinueReply = (reply: AssistantMessage): boolean => {
  if (
    !reply.prefix ||
    reply.stopReason === 'refusal' ||
    reply.stopReason === 'tool_use' ||
    reply.blocks.some(
      (block) =>
        block.type === 'server_tool_use' ||
        block.type === 'pocketdsh_tool' ||
        block.type === 'web_search_tool_result' ||
        block.type === 'web_fetch_tool_result' ||
        (block.type === 'text' && block.isTemplate)
    )
  ) {
    return false
  }
  return (
    reply.status === 'stopped' || (reply.status === 'done' && reply.stopReason === 'max_tokens')
  )
}

/**
 * 已结束或停止且有回答或已完成工具结果的轮次进入上下文；安全拒绝不回传。
 * 服务端模板提示不进入上下文。
 */
const isUsableReply = (message: Message): message is AssistantMessage =>
  message.role === 'assistant' &&
  (message.status === 'done' || message.status === 'stopped' ||
    (message.status === 'error' && (!!message.instructionNotes?.length || !!message.contextInjections?.some(replaysContext)))) &&
  message.stopReason !== 'refusal' &&
  !message.blocks.some((block) => block.type === 'text' && block.isTemplate) &&
  (getReplyText(message) !== '' || !!message.toolResults?.length || !!message.instructionNotes?.length ||
    !!message.contextInjections?.some(replaysContext))

/** 有文件时用内容块数组：先文件后文本，文件按 Files API 的 file_id 引用 */
const toUserParam = ({ content, files }: UserMessage, context = ''): Extract<MessageParam, { role: 'user' }> => {
  const blocks = toFileBlocks(files)
  const text = [content, context].filter(Boolean).join('\n\n')
  return blocks.length === 0
    ? { role: 'user', content: text }
    : {
        role: 'user',
        content: [...blocks, ...(text ? [{ type: 'text' as const, text }] : [])],
      }
}

/**
 * assistant 的内容块按历史与续写场景转换：
 * - 历史思考及其签名不回传；开启思考时续写只保留本轮非空白思考及其签名；
 * - 文本块去掉 citations（服务端忽略）。相邻文本直接拼接，被思考或工具隔开的文本用空行连接；
 *   省略历史思考后仍保留其前后正文的空行；
 * - 服务端工具只保留 read_link，本地工具由 toRequestMessages 按步骤成对插入；
 * - 阅读链接结果原样回传，保留 signature：服务端解密后将页面拼回该轮提问末尾；
 */
const toAssistantParam = (
  { blocks }: AssistantMessage,
  prefix = false,
  thinking = false
): Extract<MessageParam, { role: 'assistant' }> => {
  const content: AssistantBlockParam[] = []
  // 成功阅读的网页靠签名恢复正文；缺少有效签名时，调用与结果都不回传。
  const unsignedReadLinks = new Set(
    blocks.flatMap((block) =>
      block.type === 'web_fetch_tool_result' &&
      block.kind === 'read_link' &&
      block.content.type === 'web_fetch_result' &&
      !block.signature?.trim()
        ? [block.tool_use_id]
        : []
    )
  )
  /** 正在拼接的文本块；遇到任何非文本块（含不回传的思考块）就结束 */
  let text: TextBlockParam | null = null
  for (const block of blocks) {
    // 空思考不改变续写位置，也不应把两段正文隔开，导致后端额外插入空行。
    if (prefix && block.type === 'thinking' && !block.thinking.trim()) {
      continue
    }
    if (block.type === 'text') {
      if (text) {
        text.text += block.text
      } else {
        const previous = content.at(-1)
        text = {
          type: 'text',
          text: `${previous?.type === 'text' ? '\n\n' : ''}${block.text}`,
        }
        content.push(text)
      }
      continue
    }
    text = null
    if (prefix && thinking && block.type === 'thinking') {
      // 续写保留本轮思考，历史轮次的思考省略。
      const { type, thinking, signature } = block
      content.push({ type, thinking, signature: signature ?? '' })
    } else if (
      block.type === 'server_tool_use' &&
      block.kind === 'read_link' &&
      !unsignedReadLinks.has(block.id)
    ) {
      const { type, id, name, input, kind } = block
      content.push({ type, id, name, input, kind })
    } else if (
      block.type === 'web_fetch_tool_result' &&
      block.kind === 'read_link' &&
      !unsignedReadLinks.has(block.tool_use_id)
    ) {
      content.push(block)
    }
  }
  return {
    role: 'assistant',
    content: content.filter((block) => block.type !== 'text' || block.text !== ''),
  }
}

/** 历史中会进入请求上下文的轮次：提问后紧跟可用回答的才保留 */
export const getContextRounds = (history: Message[]): [UserMessage, AssistantMessage][] => {
  const rounds: [UserMessage, AssistantMessage][] = []
  for (let i = 0; i + 1 < history.length; i++) {
    const [user, reply] = [history[i], history[i + 1]]
    if (user.role === 'user' && isUsableReply(reply)) {
      rounds.push([user, reply])
      i++
    }
  }
  return rounds
}

export const instructionReplay = (
  history: Message[],
  prefix: AssistantMessage | undefined,
  state: WorkspaceInstructionState | undefined,
) => {
  const notes = getContextRounds(history).flatMap(([, reply]) => reply.instructionNotes ?? [])
    .concat(prefix?.instructionNotes ?? [])
  const baseline = notes.findLastIndex(({ id }) => id === state?.baseline)
  const baselineVisible = baseline >= 0 && notes.at(-1)?.id === state?.last
  return {
    baselineVisible,
    instructionNotes: baselineVisible ? notes.slice(baseline).map(({ text }) => text).filter(Boolean) : [],
  }
}

export const runtimeReplay = (
  history: Message[], prefix: AssistantMessage | undefined, previous: ContextInjection | undefined,
) => {
  if (!previous) {
    return undefined
  }
  const contains = (reply: AssistantMessage) => reply.contextInjections?.some(({ id }) => id === previous.id)
  return { text: previous.text, sections: previous.source.sections,
    retained: !!(prefix && contains(prefix) || getContextRounds(history).some(([, reply]) => contains(reply))) }
}

/**
 * 把会话转成请求的 messages：只保留「提问 + 有回答的回复」成对的轮次，最后接上本轮提问。
 * 失败或没有回答的轮次不进上下文。续写时末尾再带上本轮 assistant。
 */
export const toRequestMessages = (
  history: Message[],
  question: UserMessage,
  prefix?: AssistantMessage,
  thinking = prefix?.thinking ?? false,
  latestReminder?: string,
  contextSummary?: string,
  clockText?: string,
  runtimeText?: string,
  nativeTools = false,
  imageRefs?: { id: string; ref: string }[],
): MessageParam[] => {
  const messages: MessageParam[] = []
  const usedCalls = new Set<string>()
  let previousReminder: string | undefined
  const appendReminder = (reminder: string | undefined) => {
    // 仅在当前分支首次出现或内容变化时插入快照；缺少快照的消息保持原有内容。
    if (reminder && reminder !== previousReminder) {
      messages.push({ role: 'latest_reminder', content: reminder })
      previousReminder = reminder
    }
  }
  for (const [user, reply] of getContextRounds(history)) {
    const readings = (reply.contextInjections ?? []).filter(replaysContext)
    // Without an attachment or text the historical user message would be empty.
    // Keep the textual record in that case so its tool results are still available.
    const hasPrompt = !!user.content || toFileBlocks(user.files).length > 0
    const replay = nativeTools && hasPrompt ? replayTools(reply, usedCalls) : undefined
    const context = [replay?.fallback ?? renderAgentHistory(reply), ...(reply.instructionNotes ?? []).map(({ text }) => text),
      ...readings.filter(({ beforeBlock }) => beforeBlock === 0).map(({ text }) => text)]
      .filter(Boolean).join('\n\n')
    // 历史提问没有文字、附件也都没有 serverId 时，提问为空，连同回答一起省略。
    if (!context && !hasPrompt) {
      continue
    }
    appendReminder(reply.latestReminder)
    messages.push(toUserParam(user, context))
    let start = 0
    const flush = (end: number) => {
      const assistant = toAssistantParam({ ...reply, blocks: reply.blocks.slice(start, end) })
      if (assistant.content.length) {messages.push(assistant)}
      start = end
      return assistant
    }
    const boundaries = new Map<number, string[]>()
    for (const { beforeBlock, text } of readings) {
      if (beforeBlock > 0) {
        const at = Math.min(beforeBlock, reply.blocks.length)
        const notes = boundaries.get(at) ?? []
        notes.push(text)
        boundaries.set(at, notes)
      }
    }
    for (let i = 0; i <= reply.blocks.length; i++) {
      const notes = boundaries.get(i)
      if (notes) {
        flush(i)
        messages.push({ role: 'user', content: notes.join('\n\n') })
      }
      const first = replay?.pairs.get(i)
      if (!first) {continue}
      const batch = [first]
      const assistant = flush(i)
      while (!boundaries.has(i + 1)) {
        const next = replay?.pairs.get(i + 1)
        if (!next || next.step !== first.step) {break}
        batch.push(next)
        i++
      }
      if (!assistant.content.length) {messages.push(assistant)}
      assistant.content.push(...batch.map(({ call }) => call))
      for (const { result } of batch) {
        if (result.name === 'read_image' && result.imageRef && !result.isError) {
          imageRefs?.push({ id: result.id, ref: result.imageRef })
        }
      }
      messages.push({ role: 'user', content: batch.map(({ result }) => ({
        type: 'tool_result' as const, tool_use_id: result.id, content: result.output, is_error: result.isError,
      })) })
      start = i + 1
    }
    flush(reply.blocks.length)
  }
  appendReminder(latestReminder)
  const currentContext = [
    prefix && renderAgentHistory(prefix),
    ...(prefix?.instructionNotes ?? []).map(({ text }) => text),
    ...(prefix?.contextInjections ?? []).filter(replaysContext).map(({ text }) => text),
    runtimeText,
    clockText,
  ].filter(Boolean).join('\n\n')
  messages.push(toUserParam(question, currentContext))
  if (prefix?.prefix) {
    const assistant = toAssistantParam(prefix, true, thinking)
    // 没有非空白正文或有效思考时直接重发原问题，避免服务端拒绝空 Prefill。
    if (
      assistant.content.some(
        (block) =>
          (block.type === 'text' && block.text.trim()) ||
          (block.type === 'thinking' && block.thinking.trim())
      )
    ) {
      messages.push(assistant)
    }
  }
  if (contextSummary) {
    const firstUser = messages.find((message) => message.role === 'user')
    if (firstUser) {
      const context = `Prior conversation summary (background only):\n${contextSummary}\n\nCurrent conversation:\n`
      if (typeof firstUser.content === 'string') {
        firstUser.content = context + firstUser.content
      } else {
        const text = firstUser.content.find((block) => block.type === 'text')
        if (text) {
          text.text = context + text.text
        } else {
          firstUser.content.push({ type: 'text', text: context })
        }
      }
    }
  }
  return messages
}

/** 思考用时（秒），至少 1 秒 */
export const getThinkingSeconds = (startedAt: number, endedAt: number) =>
  Math.max(1, Math.round((endedAt - startedAt) / 1000))
