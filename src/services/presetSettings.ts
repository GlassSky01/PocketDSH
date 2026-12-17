import { create } from 'zustand'
import { createId } from '../utils/id.js'

export type PromptPreset = { id: string; title: string; prompt: string }

export const officialPreset: PromptPreset = {
  id: 'official',
  title: '官方预设',
  prompt: 'You are an AI agent powered by DeepSeek Harness.',
}

export const nextPresetTitle = (custom: PromptPreset[]) => {
  const used = new Set(custom.map(({ title }) => title))
  let index = custom.length + 1
  while (used.has('预设' + index)) {index++}
  return '预设' + index
}

type PresetSettings = { legacyId: string; custom: PromptPreset[]; activeId: string }

const storageKey = 'pocket-dsh:prompt-presets.v1'
const defaults: PresetSettings = { legacyId: officialPreset.id, custom: [], activeId: officialPreset.id }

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
      // Older presets only stored a prompt. Keep IDs stable for existing sessions.
      const used = new Set(custom.map(({ title }) => typeof title === 'string' ? title.trim() : ''))
      let index = 1
      for (const preset of custom) {
        if (typeof preset.title === 'string' && preset.title.trim()) {continue}
        while (used.has('预设' + index)) {index++}
        preset.title = '预设' + index++
      }
      const activeId = custom.some(({ id }) => id === saved.activeId)
        ? saved.activeId
        : officialPreset.id
      return { custom, activeId, legacyId: saved.legacyId ?? activeId }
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

export const rememberPreset = (activeId: string) => {
  const { custom } = usePresetSettings.getState()
  if (activeId === officialPreset.id || custom.some(({ id }) => id === activeId)) {
    const next = { ...usePresetSettings.getState(), custom, activeId }
    try {persist(next)} catch {usePresetSettings.setState(next)}
  }
}

export const savePreset = (title: string, prompt: string, id?: string) => {
  if (!title.trim() || !prompt.trim()) {throw new Error('Missing preset title or prompt')}
  const { custom, activeId } = usePresetSettings.getState()
  const next = id
    ? custom.map((preset) => (preset.id === id ? { id, title: title.trim(), prompt } : preset))
    : [...custom, { id: createId(), title: title.trim(), prompt }]
  persist({ ...usePresetSettings.getState(), custom: next, activeId })
}

export const removePreset = (id: string) => {
  const { custom, activeId } = usePresetSettings.getState()
  persist({
    ...usePresetSettings.getState(),
    custom: custom.filter((preset) => preset.id !== id),
    activeId: activeId === id ? officialPreset.id : activeId,
  })
}

export const resolvePreset = (id: string | undefined, state = usePresetSettings.getState()) =>
  state.custom.find((preset) => preset.id === (id ?? state.legacyId)) ?? officialPreset

export const getSystemPrompt = (id?: string) => {
  return resolvePreset(id).prompt
}
