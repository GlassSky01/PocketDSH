import type {
  ContextInjection,
  ContentBlockDelta,
  LocalToolEvent,
  LocalStepEvent,
  LocalAgentEvent,
  MessageStreamEvent,
  MessageUsage,
  OutputBlockStart,
  TextCitation,
  WorkspaceFileChange,
  WorkspaceDiffHunk,
} from './types.js'

const isRecord = (value: unknown): value is Record<string, unknown> =>
  value !== null && typeof value === 'object' && !Array.isArray(value)

const isString = (value: unknown): value is string => typeof value === 'string'
const isOptionalString = (value: unknown) => value === undefined || isString(value)
const isNullableString = (value: unknown) => value == null || isString(value)
const isIndex = (value: unknown) => Number.isSafeInteger(value) && (value as number) >= 0

const isCitation = (value: unknown): value is TextCitation =>
  isRecord(value) &&
  value.type === 'web_search_result_location' &&
  isString(value.url) &&
  isNullableString(value.title)

/** 只检查消费内容所需的字段，签名及服务端附带的信息保持原样。 */
const readBlock = (value: unknown): OutputBlockStart | null => {
  if (!isRecord(value)) {
    return null
  }
  switch (value.type) {
    case 'text':
      if (!isString(value.text)) {
        return null
      }
      return {
        ...value,
        type: 'text',
        text: value.text,
        ...(value.citations === undefined
          ? {}
          : {
              citations: Array.isArray(value.citations) ? value.citations.filter(isCitation) : [],
            }),
      }
    case 'thinking':
      if (!isString(value.thinking)) {
        return null
      }
      return {
        ...value,
        signature: isOptionalString(value.signature) ? value.signature : undefined,
      } as OutputBlockStart
    case 'server_tool_use': {
      const input = value.input
      if (
        !isString(value.id) ||
        !['search', 'deep_search', 'read_link', 'image_search', 'deep_image_search'].includes(
          value.kind as string
        ) ||
        !['deepseek_web_search', 'deepseek_read_url'].includes(value.name as string) ||
        !isRecord(input)
      ) {
        return null
      }
      switch (input.action) {
        case 'search':
          if (!Array.isArray(input.queries) || !input.queries.every(isString)) {
            return null
          }
          break
        case 'open_page':
        case 'read_link':
          if (!isString(input.url)) {
            return null
          }
          break
        case 'find_in_page':
          if (!isString(input.url) || !isString(input.pattern)) {
            return null
          }
          break
        default:
          return null
      }
      break
    }
    case 'web_search_tool_result':
      if (
        !isString(value.tool_use_id) ||
        !['search', 'deep_search', 'image_search', 'deep_image_search'].includes(
          value.kind as string
        ) ||
        !Array.isArray(value.content)
      ) {
        return null
      }
      return {
        ...value,
        content: value.content.filter((item) => {
          if (!isRecord(item)) {
            return false
          }
          if (item.type === 'web_search_tool_result_error') {
            return isString(item.error_code)
          }
          return (
            item.type === 'web_search_result' &&
            isString(item.url) &&
            isString(item.title) &&
            isNullableString(item.snippet) &&
            isNullableString(item.site_name) &&
            isNullableString(item.site_icon) &&
            isNullableString(item.page_age)
          )
        }),
      } as OutputBlockStart
    case 'web_fetch_tool_result': {
      const content = value.content
      if (
        !isString(value.tool_use_id) ||
        !['read_link', 'deep_search'].includes(value.kind as string) ||
        !isRecord(content)
      ) {
        return null
      }
      if (content.type === 'web_fetch_tool_result_error') {
        if (!isString(content.error_code)) {
          return null
        }
      } else if (
        content.type !== 'web_fetch_result' ||
        !isString(content.url) ||
        !isRecord(content.content) ||
        !isNullableString(content.content.title) ||
        !isNullableString(content.published_at)
      ) {
        return null
      }
      return {
        ...value,
        signature: isOptionalString(value.signature) ? value.signature : undefined,
      } as OutputBlockStart
    }
    case 'tool_use':
      // 不展示客户端工具内容；交给回复归并层关闭这条回复的续写能力。
      break
    default:
      return null
  }
  return value as OutputBlockStart
}

const readDelta = (value: unknown): ContentBlockDelta | null => {
  if (!isRecord(value)) {
    return null
  }
  switch (value.type) {
    case 'text_delta':
      return isString(value.text) ? (value as ContentBlockDelta) : null
    case 'thinking_delta':
      return isString(value.thinking) ? (value as ContentBlockDelta) : null
    case 'signature_delta':
      return isString(value.signature) ? (value as ContentBlockDelta) : null
    case 'citations_delta':
      return isCitation(value.citation) ? (value as ContentBlockDelta) : null
    default:
      return null
  }
}

const readUsage = (value: unknown): Partial<MessageUsage> | undefined => {
  if (!isRecord(value)) {
    return undefined
  }
  const usage: Partial<MessageUsage> = {}
  for (const key of [
    'input_tokens', 'cache_creation_input_tokens', 'cache_read_input_tokens', 'output_tokens',
  ] as const) {
    const count = value[key]
    if (isIndex(count)) {
      usage[key] = count as number
    }
  }
  const tools = value.server_tool_use
  if (isRecord(tools) && isIndex(tools.web_search_requests) && isIndex(tools.tool_search)) {
    usage.server_tool_use = {
      web_search_requests: tools.web_search_requests as number,
      tool_search: tools.tool_search as number,
    }
  }
  return Object.keys(usage).length > 0 ? usage : undefined
}

export const readLocalToolEvent = (value: unknown): LocalToolEvent | null => {
  if (
    !isRecord(value) || value.type !== 'pocketdsh_tool' ||
    !isString(value.id) || !isString(value.name) ||
    !['wip', 'done', 'failed'].includes(value.status as string)
  ) {
    return null
  }
  return {
    type: 'pocketdsh_tool',
    id: value.id,
    name: value.name,
    status: value.status as LocalToolEvent['status'],
    durationMs: isIndex(value.durationMs) ? value.durationMs as number : undefined,
    input: isString(value.input) ? value.input : undefined,
  }
}

export const readLocalStepEvent = (value: unknown): LocalStepEvent | null => {
  if (!isRecord(value) || value.type !== 'pocketdsh_step' || !isRecord(value.metrics)) {
    return null
  }
  const metrics = value.metrics
  const count = (key: string) => isIndex(metrics[key]) ? metrics[key] as number : undefined
  return {
    type: 'pocketdsh_step',
    metrics: {
      llmMs: count('llmMs'), ttftMs: count('ttftMs'), decodeMs: count('decodeMs'),
      promptTokens: count('promptTokens'), outputTokens: count('outputTokens'),
      toolDefinitionTokens: count('toolDefinitionTokens'),
    },
  }
}

export const validHunk = (h: unknown): h is WorkspaceDiffHunk => {
  if (!isRecord(h) || !isIndex(h.oldStart) || !isIndex(h.newStart) || !h.oldStart || !h.newStart ||
      !Array.isArray(h.lines) || !h.lines.length || !h.lines.every((line) => isString(line) && /^[ +-]/.test(line))) {
    return false
  }
  return h.lines.filter((line: string) => line[0] !== '+').length === h.oldLines &&
    h.lines.filter((line: string) => line[0] !== '-').length === h.newLines
}

const readWorkspaceFileChange = (value: unknown): WorkspaceFileChange | undefined => {
  if (!isRecord(value) || !isString(value.path) || !value.path) {
    return undefined
  }
  const { path, state } = value
  if (state === 'binary' || state === 'oversized' || state === 'unavailable' || state === 'unchanged') {
    return { path, state }
  }
  if (state === 'text' && typeof value.added === 'number' && typeof value.deleted === 'number' &&
    isIndex(value.added) && isIndex(value.deleted)) {
    return { path, state, added: value.added, deleted: value.deleted, coarse: value.coarse === true || undefined,
      hunks: Array.isArray(value.hunks) && value.hunks.every(validHunk) ? value.hunks : undefined,
      diffRef: isString(value.diffRef) && /^[a-f0-9-]{36}$/.test(value.diffRef) ? value.diffRef : undefined,
      diffPages: typeof value.diffPages === 'number' && isIndex(value.diffPages) ? value.diffPages : undefined,
      diffClipped: value.diffClipped === true || undefined,
      diffOmitted: value.diffOmitted === true || undefined }
  }
  return undefined
}

const readPatchDiagnostic = (value: unknown): import('./types.js').PatchDiagnostic | undefined => {
  if (!isRecord(value) || typeof value.index !== 'number' || typeof value.patchLine !== 'number' ||
      !isIndex(value.index) || !isIndex(value.patchLine) ||
      !isString(value.kind) || !isString(value.path)) {
    return undefined
  }
  const { index, patchLine, kind, path, status } = value
  if (status !== 'refused' && status !== 'completed' && status !== 'skipped' &&
      status !== 'rolled_back' && status !== 'failed' && status !== 'unknown') {
    return undefined
  }
  return { index, patchLine, kind, path, status,
    code: isString(value.code) ? value.code : undefined,
    hunkLine: typeof value.hunkLine === 'number' && isIndex(value.hunkLine) ? value.hunkLine : undefined,
    stage: value.stage === 'context' || value.stage === 'oldLines' ? value.stage : undefined,
    destination: isString(value.destination) ? value.destination : undefined,
    message: isString(value.message) ? value.message : undefined,
    destinationWritten: value.destinationWritten === true || undefined }
}

export const readRecordedTool = (value: unknown) => {
  if (!isRecord(value) || !isString(value.id) || !isString(value.name) ||
    !isString(value.input) || !isString(value.output) || typeof value.isError !== 'boolean') {
    return null
  }
  return { id: value.id, name: value.name, input: value.input, output: value.output, isError: value.isError,
    approval: value.approval === 'approved' || value.approval === 'rejected' ? value.approval : undefined,
    imageRef: value.name === 'read_image' && !value.isError && isString(value.imageRef) ? value.imageRef : undefined,
    presented: value.name === 'present' && !value.isError && Array.isArray(value.presented)
      ? value.presented.slice(0, 4).flatMap((file: unknown) => isRecord(file) && isString(file.path) &&
        isString(file.description) && isString(file.binding)
        ? [{ path: file.path, description: file.description, binding: file.binding }] : []) : undefined,
    errorCode: isString(value.errorCode) ? value.errorCode : undefined,
    activityId: isString(value.activityId) ? value.activityId : undefined,
    outputRef: isString(value.outputRef) ? value.outputRef : undefined,
    patchDiagnostics: Array.isArray(value.patchDiagnostics)
      ? value.patchDiagnostics.map(readPatchDiagnostic).filter((item) => item !== undefined) : undefined,
    workspaceChanges: Array.isArray(value.workspaceChanges)
      ? value.workspaceChanges.map(readWorkspaceFileChange).filter((change) => change !== undefined) : undefined,
    workspaceChange: value.isError ? undefined : readWorkspaceFileChange(value.workspaceChange) }
}

export const readContextInjection = (value: unknown): ContextInjection | null => {
  if (!isRecord(value) || !isString(value.id) || !isString(value.text) || !isIndex(value.at) ||
    !isRecord(value.source) || !isString(value.source.kind) || !isIndex(value.beforeBlock)) {
    return null
  }
  return { id: value.id, text: value.text, at: value.at as number, beforeBlock: value.beforeBlock as number,
    source: { ...value.source, kind: value.source.kind },
    workspaceChanges: ['tool-jobs', 'subagent-settled', 'workflow-notice'].includes(value.source.kind) &&
      Array.isArray(value.workspaceChanges)
      ? value.workspaceChanges.map(readWorkspaceFileChange).filter((change) => change !== undefined) : undefined,
    clockStep: value.source.kind === 'time-context' && isIndex(value.clockStep) ? value.clockStep as number : undefined }
}

export const readLocalAgentEvent = (value: unknown): LocalAgentEvent | null => {
  if (!isRecord(value)) {
    return null
  }
  if (value.type === 'pocketdsh_result') {
    const result = readRecordedTool(value.result)
    return result && { type: value.type, result }
  }
  if (value.type === 'pocketdsh_context' && isRecord(value.context)) {
    const context = readContextInjection({ ...value.context, beforeBlock: 0 })
    return context && { type: value.type, context }
  }
  const state = value.state
  if (value.type !== 'pocketdsh_instructions' || !isRecord(state) || !isString(state.workspace) ||
    !Array.isArray(state.directories) || !state.directories.every(isString)) {
    return null
  }
  const files = isRecord(state.files)
    ? Object.fromEntries(Object.entries(state.files).flatMap(
        ([path, digest]) => typeof digest === 'string' ? [[path, digest] as const] : []
      ))
    : undefined
  const note = isRecord(value.note) && isString(value.note.id) && isString(value.note.text)
    ? { id: value.note.id, text: value.note.text } : undefined
  return {
    type: value.type, note,
    state: {
      workspace: state.workspace,
      directories: state.directories,
      tracked: Array.isArray(state.tracked) ? state.tracked.filter(isString) : undefined,
      identity: isString(state.identity) ? state.identity : undefined,
      baseline: isString(state.baseline) ? state.baseline : undefined,
      last: isString(state.last) ? state.last : undefined,
      files,
      excluded: Array.isArray(state.excluded) ? state.excluded.filter(isString) : undefined,
    },
  }
}

/** 未识别或无法安全消费的事件静默丢弃，不影响后续有效内容与正常结束。 */
export const readMessageEvent = (value: unknown): MessageStreamEvent | null => {
  if (!isRecord(value)) {
    return null
  }
  switch (value.type) {
    case 'pocketdsh_tool':
      return readLocalToolEvent(value)
    case 'pocketdsh_step':
      return readLocalStepEvent(value)
    case 'pocketdsh_result':
    case 'pocketdsh_context':
    case 'pocketdsh_instructions':
      return readLocalAgentEvent(value)
    case 'message_start':
      if (!isRecord(value.message)) {
        return null
      }
      return {
        ...value,
        message: {
          ...value.message,
          usage: readUsage(value.message.usage),
        },
      } as MessageStreamEvent
    case 'content_block_start': {
      const block = readBlock(value.content_block)
      return isIndex(value.index) && block
        ? { type: 'content_block_start', index: value.index as number, content_block: block }
        : null
    }
    case 'content_block_delta': {
      const delta = readDelta(value.delta)
      return isIndex(value.index) && delta
        ? { type: 'content_block_delta', index: value.index as number, delta }
        : null
    }
    case 'content_block_stop':
      if (!isIndex(value.index)) {
        return null
      }
      break
    case 'message_delta':
      if (
        !isRecord(value.delta) ||
        !['end_turn', 'max_tokens', 'tool_use', 'refusal'].includes(
          value.delta.stop_reason as string
        )
      ) {
        return null
      }
      return {
        ...value,
        delta: {
          ...value.delta,
          title: isOptionalString(value.delta.title) ? value.delta.title : undefined,
        },
        usage: readUsage(value.usage),
      } as MessageStreamEvent
    case 'message_stop':
      break
    default:
      return null
  }
  return value as MessageStreamEvent
}
