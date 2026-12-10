import {
  anthropicEndpoint,
  defaultBaseURL,
  openAIEndpoint,
  supportsDeepSeekChatExtras,
  type ModelProvider,
} from '../modelSettings.js'
import { ApiError, hasFile, request, streamMessage, textRequestMessages } from './client.js'
import type { AndroidFileTools } from '../android/network.js'
import { readServerSentEvents } from './sse.js'
import type { CreateMessageRequest, MessageStreamEvent, StopReason } from './types.js'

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
  error?: { message?: string; code?: string }
}

export async function* streamProviderMessage(
  provider: ModelProvider,
  modelMaxTokens: number | undefined,
  apiKey: string,
  body: CreateMessageRequest,
  signal: AbortSignal,
  fileTools?: AndroidFileTools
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
      fileTools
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

  const response = await request(openAIEndpoint(base, 'chat/completions'), {
    method: 'POST',
    redirect: 'error',
    headers: { ...bearer(apiKey), 'Content-Type': 'application/json', Accept: 'text/event-stream' },
    body: JSON.stringify({
      model: body.model,
      messages: [{ role: 'system', content: body.system }, ...textRequestMessages(body.messages)],
      ...(modelMaxTokens ? { max_tokens: modelMaxTokens } : {}),
      ...(provider.deepSeekReasoning
        ? {
            thinking: body.thinking,
            ...(body.output_config ? { reasoning_effort: body.output_config.effort } : {}),
          }
        : {}),
      stream: true,
    }),
    signal,
    workspace: fileTools ? { ...fileTools, openAI: true } : undefined,
  })
  if (!response.body || !response.headers.get('Content-Type')?.includes('text/event-stream')) {
    throw new ApiError('protocol', 'Expected a text/event-stream response.')
  }

  const opened = new Set<number>()
  let finish: StopReason | undefined
  for await (const { data } of readServerSentEvents(response.body, signal)) {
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
    const choice = chunk.choices?.[0]
    if (choice?.finish_reason) {
      finish = choice.finish_reason === 'length' ? 'max_tokens' : 'end_turn'
    }
    const thinking = choice?.delta?.reasoning_content
    const text = choice?.delta?.content
    if (thinking) {
      if (!opened.has(0)) {
        opened.add(0)
        yield {
          type: 'content_block_start',
          index: 0,
          content_block: { type: 'thinking', thinking: '', signature: '' },
        }
      }
      yield { type: 'content_block_delta', index: 0, delta: { type: 'thinking_delta', thinking } }
    }
    if (text) {
      if (!opened.has(1)) {
        opened.add(1)
        yield { type: 'content_block_start', index: 1, content_block: { type: 'text', text: '' } }
      }
      yield { type: 'content_block_delta', index: 1, delta: { type: 'text_delta', text } }
    }
  }
  if (!finish) {
    throw new ApiError('interrupted', '')
  }
  for (const index of opened) {
    yield { type: 'content_block_stop', index }
  }
  yield { type: 'message_delta', delta: { stop_reason: finish, stop_sequence: null } }
  yield { type: 'message_stop' }
}
