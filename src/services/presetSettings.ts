import { create } from 'zustand'
import { createId } from '../utils/id.js'

export type PromptPreset = { id: string; prompt: string }

export const officialPreset: PromptPreset = {
  id: 'official',
  prompt: 'You are an AI agent powered by DeepSeek Harness.',
}

type PresetSettings = { custom: PromptPreset[]; activeId: string }

const storageKey = 'pocket-dsh:prompt-presets.v1'
const defaults: PresetSettings = { custom: [], activeId: officialPreset.id }

const read = (): PresetSettings => {
  try {
    const saved = JSON.parse(localStorage.getItem(storageKey) ?? 'null') as PresetSettings | null
    if (Array.isArray(saved?.custom)) {
      const custom = saved.custom.filter(
        (preset) =>
          typeof preset?.id === 'string' &&
          preset.id !== officialPreset.id &&
          typeof preset.prompt === 'string' &&
          preset.prompt.trim()
      )
      const activeId = custom.some(({ id }) => id === saved.activeId)
        ? saved.activeId
        : officialPreset.id
      return { custom, activeId }
    }
  } catch {
    // A missing or invalid local configuration uses the built-in preset.
  }
  return defaults
}

export const usePresetSettings = create<PresetSettings>(read)

const persist = (settings: PresetSettings) => {
  localStorage.setItem(storageKey, JSON.stringify(settings))
  usePresetSettings.setState(settings)
}

export const selectPreset = (activeId: string) => {
  const { custom } = usePresetSettings.getState()
  if (activeId === officialPreset.id || custom.some(({ id }) => id === activeId)) {
    persist({ custom, activeId })
  }
}

export const savePreset = (prompt: string, id?: string) => {
  const { custom, activeId } = usePresetSettings.getState()
  const next = id
    ? custom.map((preset) => (preset.id === id ? { id, prompt } : preset))
    : [...custom, { id: createId(), prompt }]
  persist({ custom: next, activeId })
}

export const removePreset = (id: string) => {
  const { custom, activeId } = usePresetSettings.getState()
  persist({
    custom: custom.filter((preset) => preset.id !== id),
    activeId: activeId === id ? officialPreset.id : activeId,
  })
}

export const getSystemPrompt = () => {
  const { custom, activeId } = usePresetSettings.getState()
  return custom.find(({ id }) => id === activeId)?.prompt ?? officialPreset.prompt
}
