import { create } from 'zustand'
import { isAndroidApp } from './android/bridge.js'
import { readAndroidKey, saveAndroidKey } from './android/credentials.js'

export type ModelProtocol = 'deepseek' | 'openai-completions' | 'anthropic-messages'
export const deepSeekEfforts = ['off', 'low', 'high', 'max'] as const
export type ReasoningEffort = (typeof deepSeekEfforts)[number]
export type ModelSelection = {
  providerId: string
  modelId: string
  reasoningEffort?: ReasoningEffort
}

export type ModelEntry = {
  id: string
  name: string
  contextWindow?: number
  maxTokens?: number
  image?: boolean
}

export type ModelProvider = {
  id: string
  name: string
  baseURL: string
  protocol: ModelProtocol
  apiKey: string
  models: ModelEntry[]
  maxRetries?: number
  deepSeekReasoning?: boolean
}

export const deepSeekProvider: ModelProvider = {
  id: 'deepseek',
  name: 'DeepSeek API',
  protocol: 'deepseek',
  baseURL: '',
  apiKey: '',
  models: [
    { id: 'deepseek-flash', name: '', image: true },
    { id: 'deepseek-v4-pro', name: '' },
  ],
}

const storageKey = 'pocket-dsh:model-providers.v1'
type ModelSettings = { providers: ModelProvider[]; active: ModelSelection }
const defaults: ModelSettings = {
  providers: [deepSeekProvider],
  active: { providerId: deepSeekProvider.id, modelId: deepSeekProvider.models[0].id },
}

const read = (): ModelSettings => {
  try {
    const saved = JSON.parse(localStorage.getItem(storageKey) ?? 'null') as ModelSettings | null
    if (saved?.providers.some(({ id }) => id === deepSeekProvider.id)) {
      return isAndroidApp
        ? {
            ...saved,
            providers: saved.providers.map((provider) => ({
              ...provider,
              apiKey: readAndroidKey(`provider:${provider.id}`) ?? '',
            })),
          }
        : saved
    }
  } catch {
    // Corrupt or unavailable browser storage falls back to the built-in provider.
  }
  return defaults
}

export const useModelSettings = create<ModelSettings>(read)

const save = (state: ModelSettings) => {
  const stored = isAndroidApp
    ? { ...state, providers: state.providers.map((provider) => ({ ...provider, apiKey: '' })) }
    : state
  localStorage.setItem(storageKey, JSON.stringify(stored))
  useModelSettings.setState(state)
}

export const saveProvider = async (provider: ModelProvider) => {
  if (isAndroidApp) {
    await saveAndroidKey(`provider:${provider.id}`, provider.apiKey || null)
  }
  const { providers, active } = useModelSettings.getState()
  const next = providers.some(({ id }) => id === provider.id)
    ? providers.map((entry) => (entry.id === provider.id ? provider : entry))
    : [...providers, provider]
  save({
    providers: next,
    active:
      active.providerId === provider.id && !provider.models.some(({ id }) => id === active.modelId)
        ? { providerId: provider.id, modelId: provider.models[0].id }
        : active,
  })
}

export const chooseModel = (active: ModelSelection) => {
  save({ providers: useModelSettings.getState().providers, active })
}

export const removeProvider = async (providerId: string) => {
  if (isAndroidApp) {
    await saveAndroidKey(`provider:${providerId}`, null)
  }
  const { providers, active } = useModelSettings.getState()
  const next = providers.filter(({ id }) => id !== providerId)
  const fallback = next.find(({ id }) => id === deepSeekProvider.id) ?? deepSeekProvider
  save({
    providers: next,
    active:
      active.providerId === providerId
        ? { providerId: fallback.id, modelId: fallback.models[0].id }
        : active,
  })
}

export const defaultBaseURL = (provider: ModelProvider) =>
  provider.protocol === 'deepseek' ? `${__API_ORIGIN__}/anthropic` : ''

export const effectiveKey = (provider: ModelProvider, legacyKey: string | null) =>
  provider.apiKey ||
  (provider.protocol === 'deepseek' && !provider.baseURL ? (legacyKey ?? '') : '')

export const resolveModel = ({ providers, active }: ModelSettings, override?: ModelSelection) => {
  const configured = providers.find(({ id }) => id === override?.providerId)
  const useOverride = configured?.models.some(({ id }) => id === override?.modelId)
  const selection = useOverride && override ? override : active
  const provider = providers.find(({ id }) => id === selection.providerId) ?? deepSeekProvider
  const model = provider.models.find(({ id }) => id === selection.modelId) ?? provider.models[0]
  return {
    provider,
    model,
    selection: { ...selection, providerId: provider.id, modelId: model.id },
  }
}

export const supportsDeepSeekReasoning = (provider: ModelProvider) =>
  provider.protocol === 'deepseek' ||
  (provider.protocol === 'openai-completions' && provider.deepSeekReasoning === true)

export const modelReasoningEffort = (
  { provider, model, selection }: ReturnType<typeof resolveModel>,
  legacyThinking: boolean
): ReasoningEffort | undefined => {
  if (
    !supportsDeepSeekReasoning(provider) ||
    !deepSeekProvider.models.some(({ id }) => id === model.id)
  ) {
    return undefined
  }
  return selection.reasoningEffort ?? (legacyThinking ? 'high' : 'off')
}

export const getModelConnection = (legacyKey: string | null, override?: ModelSelection) => {
  const route = resolveModel(useModelSettings.getState(), override)
  return {
    ...route,
    apiKey: effectiveKey(route.provider, legacyKey),
  }
}

export const supportsDeepSeekSpeech = (provider: ModelProvider) =>
  (provider.protocol === 'deepseek' && !provider.baseURL) ||
  (provider.protocol === 'openai-completions' &&
    provider.id === 'deepseek-openai' &&
    /^https:\/\/api\.deepseek\.com(?:\/v1)?\/?$/i.test(provider.baseURL) &&
    __API_ORIGIN__ === 'https://api.deepseek.com')

export const supportsDeepSeekChatExtras = (provider: ModelProvider, modelId: string) =>
  supportsDeepSeekSpeech(provider) &&
  (modelId === 'deepseek-flash' || modelId === 'deepseek-v4-flash-vision-exp')

export const openAIEndpoint = (baseURL: string, resource: string) =>
  `${baseURL.replace(/\/$/, '')}/${resource}`

export const anthropicEndpoint = (baseURL: string, resource: string) => {
  const base = baseURL.replace(/\/$/, '')
  return `${base}${base.endsWith('/v1') ? '' : '/v1'}/${resource}`
}
