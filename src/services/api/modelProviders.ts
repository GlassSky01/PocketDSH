import {
  anthropicEndpoint,
  defaultBaseURL,
  openAIEndpoint,
  supportsDeepSeekChatExtras,
  type ModelProvider,
} from '../modelSettings.js'
import { openAIMessages } from './openAIMessages.js'
import { ApiError, hasFile, request, streamMessage } from './client.js'
import type { AndroidFileTools } from '../android/network.js'
import { readLocalAgentEvent, readLocalStepEvent, readLocalToolEvent } from './parseEvent.js'
import { readServerSentEvents } from './sse.js'
import type { CreateMessageRequest, MessageStreamEvent, MessageUsage, StopReason } from './types.js'

const bearer = (apiKey: string) => (apiKey ? { Authorization: `Bearer ${apiKey}` } : undefined)

export const listProviderModels = async (
  provider: ModelProvider,
  apiKey: string,
  signal: AbortSignal
) => {
  const base = provider.baseURL || defaultBaseURL(provider)
  const openAI = provider.protocol === 'openai-completions'
  const official = provider.protocol === 'deepseek' && !provider.baseURL
  const response = await request(
    official
      ? `${__API_ORIGIN__}/models`
      : openAI
        ? openAIEndpoint(base, 'models')
        : anthropicEndpoint(base, 'models'),
    {
      signal,
      redirect: 'error',
      headers:
        openAI || official
          ? bearer(apiKey)
          : { 'x-api-key': apiKey, 'anthropic-version': '2023-06-01' },
    }
  )
  const payload = (await response.json()) as { data?: { id?: unknown; display_name?: unknown }[] }
  return (payload.data ?? []).flatMap(({ id, display_name }) =>
    typeof id === 'string' && id.trim()
      ? [{ id, name: typeof display_name === 'string' ? display_name : '' }]
      : []
  )
}

type CompletionChunk = {
  choices?: {
    delta?: { content?: string; reasoning_content?: string }
    finish_reason?: string | null
  }[]
  usage?: {
    prompt_tokens?: number
    completion_tokens?: number
    prompt_tokens_details?: { cached_tokens?: number }
    prompt_cache_hit_tokens?: number
  } | null
  error?: { message?: string; code?: string }
}

export async function* streamProviderMessage(
  provider: ModelProvider,
  modelMaxTokens: number | undefined,
  apiKey: string,
  body: CreateMessageRequest,
  signal: AbortSignal,
  fileTools?: AndroidFileTools,
  auxiliary = false
): AsyncGenerator<MessageStreamEvent> {
  const base = provider.baseURL || defaultBaseURL(provider)
  if (provider.protocol !== 'openai-completions') {
    yield* streamMessage(
      apiKey,
      body,
      signal,
      anthropicEndpoint(base, 'messages'),
      provider.protocol === 'anthropic-messages',
      modelMaxTokens,
      fileTools,
      auxiliary
    )
    return
  }

  // Use DeepSeek's Messages stream for attachment references and search progress/citations.
  if (
    supportsDeepSeekChatExtras(provider, body.model) &&
    (hasFile(body) || body.tools?.some(({ type }) => type === 'deepseek_web_search'))
  ) {
    yield* streamMessage(apiKey, body, signal, undefined, false, modelMaxTokens, fileTools)
    return
  }

  const endpoint = openAIEndpoint(base, 'chat/completions')
  const response = await request(endpoint, {
    method: 'POST',
    redirect: 'error',
    headers: { ...bearer(apiKey), 'Content-Type': 'application/json', Accept: 'text/event-stream' },
    body: JSON.stringify({
      model: body.model,
      messages: [{ role: 'system', content: body.system }, ...openAIMessages(body.messages)],
      ...(modelMaxTokens ? { max_tokens: modelMaxTokens } : {}),
      ...(provider.deepSeekReasoning
        ? {
            thinking: body.thinking,
            ...(body.output_config ? { reasoning_effort: body.output_config.effort } : {}),
          }
        : {}),
      stream: true,
      ...(new URL(endpoint).hostname === 'api.openai.com' ? { stream_options: { include_usage: true } } : {}),
    }),
    signal,
    auxiliary,
    workspace: fileTools ? { ...fileTools, openAI: true } : undefined,
  })
  if (!response.body || !response.headers.get('Content-Type')?.includes('text/event-stream')) {
    throw new ApiError('protocol', 'Expected a text/event-stream response.')
  }

  yield* completionEvents(response.body, signal)
}

export async function* completionEvents(body: ReadableStream<Uint8Array>, signal: AbortSignal): AsyncGenerator<MessageStreamEvent> {
  let index = -1
  let active: 'thinking' | 'text' | undefined
  let finish: StopReason | undefined
  let usage: MessageUsage | undefined
  for await (const { data } of readServerSentEvents(body, signal)) {
    if (data === '[DONE]') {
      finish ??= 'end_turn'
      break
    }
    let chunk: CompletionChunk
    try {
      chunk = JSON.parse(data) as CompletionChunk
    } catch {
      continue
    }
    if (chunk.error?.message) {
      throw new ApiError('stream', chunk.error.message, undefined, chunk.error.code)
    }
    const step = readLocalStepEvent(chunk) ?? readLocalAgentEvent(chunk)
    if (step) {
      yield step
      continue
    }
    const tool = readLocalToolEvent(chunk)
    if (tool) {
      if (active) {
        yield { type: 'content_block_stop', index }
        active = undefined
      }
      yield tool
      continue
    }
    const prompt = chunk.usage?.prompt_tokens
    const output = chunk.usage?.completion_tokens
    if (typeof prompt === 'number' && Number.isSafeInteger(prompt) && prompt >= 0 &&
        typeof output === 'number' && Number.isSafeInteger(output) && output >= 0) {
      const reportedCache = chunk.usage?.prompt_tokens_details?.cached_tokens ?? chunk.usage?.prompt_cache_hit_tokens
      const cache = typeof reportedCache === 'number' && Number.isSafeInteger(reportedCache) && reportedCache >= 0
        ? Math.min(prompt, reportedCache)
        : 0
      usage = {
        input_tokens: (usage?.input_tokens ?? 0) + prompt - cache,
        cache_creation_input_tokens: 0,
        cache_read_input_tokens: (usage?.cache_read_input_tokens ?? 0) + cache,
        output_tokens: (usage?.output_tokens ?? 0) + output,
      }
    }
    const choice = chunk.choices?.[0]
    if (choice?.finish_reason) {
      finish = choice.finish_reason === 'length' ? 'max_tokens'
        : choice.finish_reason === 'tool_calls' ? 'tool_use' : 'end_turn'
    }
    for (const [kind, value] of [
      ['thinking', choice?.delta?.reasoning_content],
      ['text', choice?.delta?.content],
    ] as const) {
      if (typeof value !== 'string' || value.length === 0) {
        continue
      }
      if (kind !== active) {
        if (active) {
          yield { type: 'content_block_stop', index }
        }
        active = kind
        index++
        yield {
          type: 'content_block_start',
          index,
          content_block: kind === 'thinking'
            ? { type: 'thinking', thinking: '', signature: '' }
            : { type: 'text', text: '' },
        }
      }
      yield {
        type: 'content_block_delta',
        index,
        delta: kind === 'thinking' ? { type: 'thinking_delta', thinking: value } : { type: 'text_delta', text: value },
      }
    }
  }
  if (!finish) {
    throw new ApiError('interrupted', '')
  }
  if (active) {
    yield { type: 'content_block_stop', index }
  }
  yield { type: 'message_delta', delta: { stop_reason: finish, stop_sequence: null }, usage }
  yield { type: 'message_stop' }
}
