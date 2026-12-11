import { create } from 'zustand'
import { getSessionModelConnection } from '../../services/chat/store.js'

export type SettingsSection = 'general' | 'models' | 'presets' | 'agent'

/** 设置弹窗：侧边栏底部、没有 API Key 时的操作与 401 提示都可以打开；section 为打开时选中的分组 */
export const useSettingsDialog = create(() => ({
  open: false,
  section: 'general' as SettingsSection,
}))

export const openSettings = (section: SettingsSection) =>
  useSettingsDialog.setState({ open: true, section })

export const closeSettings = () => useSettingsDialog.setState({ open: false })

/** Open the active provider settings when the current route needs a key. */
export const ensureApiKey = (sessionId: string | null = null) => {
  const { apiKey, provider } = getSessionModelConnection(sessionId)
  if (apiKey || (provider.protocol === 'openai-completions' && !provider.deepSeekReasoning)) {
    return true
  }
  openSettings('models')
  return false
}
