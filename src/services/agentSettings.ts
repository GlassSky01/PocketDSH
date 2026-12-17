import { create } from 'zustand'
import { readAndroidKey, saveAndroidKey } from './android/credentials.js'
import { createId } from '../utils/id.js'
import { callAndroid } from './android/bridge.js'
import { defaultTimeContext, readTimeContextOptions, type TimeContextOptions } from './chat/timeContext.js'

export type McpServer = { id: string; name: string; url: string; workspace?: string }
export type FilePolicy = 'workspace-write' | 'ask' | 'read-only' | 'danger-full-access'
type AgentSettings = {
  jobWake: boolean
  shell: boolean
  autoResume: boolean
  lastCreatedPolicy: FilePolicy
  legacyPolicy: FilePolicy
  servers: McpServer[]
  instructionDirectories: Record<string, string>
  timeContext: TimeContextOptions
}

export const maxMcpServers = 4
const storageKey = 'pocket-dsh:agent.v1'
const defaults: AgentSettings = { jobWake: false, shell: false, autoResume: false, lastCreatedPolicy: 'workspace-write', legacyPolicy: 'workspace-write', servers: [], instructionDirectories: {},
  timeContext: defaultTimeContext }
const validInstructionDirectory = (path: string) => path === '.' || (path.length <= 1024 &&
  path.split('/').length <= 12 && path.split('/').every((part) =>
    part.trim() && part !== '.' && part !== '..' && !part.startsWith('.incoming-') && !/[\\\p{Cc}]/u.test(part)))

const validServer = ({ name, url }: Pick<McpServer, 'name' | 'url'>) => {
  try {
    const endpoint = new URL(url)
    return /^[a-zA-Z0-9_-]{1,20}$/.test(name) && endpoint.protocol === 'https:' &&
      !endpoint.username && !endpoint.password && !endpoint.hash &&
      endpoint.hostname !== 'appassets.androidplatform.net'
  } catch {
    return false
  }
}

export function resolveFilePolicy(value: unknown, fallback: FilePolicy): FilePolicy {
  if (value === 'request-write') {return 'ask'}
  return value === 'read-only' || value === 'ask' || value === 'workspace-write' || value === 'danger-full-access' ? value : fallback
}

export const useAgentSettings = create<AgentSettings>(() => {
  try {
    const saved = JSON.parse(localStorage.getItem(storageKey) ?? 'null') as (Partial<AgentSettings> & { filePolicy?: unknown }) | null
    const legacyPolicy = resolveFilePolicy(saved?.legacyPolicy ?? saved?.filePolicy, defaults.legacyPolicy)
    return {
      jobWake: saved?.jobWake === true,
      shell: saved?.shell === true,
      autoResume: saved?.autoResume === true,
      legacyPolicy,
      lastCreatedPolicy: resolveFilePolicy(saved?.lastCreatedPolicy, legacyPolicy),
      timeContext: readTimeContextOptions(saved?.timeContext),
      instructionDirectories: Object.fromEntries(Object.entries(saved?.instructionDirectories ?? {}).filter(
        ([, path]) => typeof path === 'string' && validInstructionDirectory(path)
      )),
      servers: Array.isArray(saved?.servers)
        ? saved.servers.filter((server) => server && typeof server.id === 'string' && validServer(server))
            .slice(0, maxMcpServers)
        : [],
    }
  } catch {
    return defaults
  }
})

const persist = (state: AgentSettings) => {
  localStorage.setItem(storageKey, JSON.stringify(state))
  useAgentSettings.setState(state)
}

export const saveShell = async (shell: boolean) => {
  persist({ ...useAgentSettings.getState(), shell })
  if (!shell) {await callAndroid('shell.reset', {})}
}

export const saveJobWake = (jobWake: boolean) => persist({ ...useAgentSettings.getState(), jobWake })

export const saveAutoResume = (autoResume: boolean) => persist({ ...useAgentSettings.getState(), autoResume })

export const rememberCreatedPolicy = (lastCreatedPolicy: FilePolicy) => {
  const next = { ...useAgentSettings.getState(), lastCreatedPolicy }
  try {persist(next)} catch {useAgentSettings.setState(next)}
}

export const saveTimeContext = (options: TimeContextOptions) =>
  persist({ ...useAgentSettings.getState(), timeContext: readTimeContextOptions(options) })

export const saveInstructionDirectory = async (workspace: string, path: string) => {
  const directory = path.trim() || '.'
  if (!validInstructionDirectory(directory)) {
    return false
  }
  const { exists } = await callAndroid<{ exists: boolean }>('workspace.checkInstructionDirectory', { id: workspace, directory })
  if (!exists) {
    return false
  }
  const state = useAgentSettings.getState()
  persist({ ...state, instructionDirectories: { ...state.instructionDirectories, [workspace]: directory } })
  return true
}

export const getMcpToken = (id: string) => readAndroidKey(`mcp:${id}`) ?? ''

export const saveMcpServer = async (server: Omit<McpServer, 'id'>, token: string, id = createId()) => {
  const { servers } = useAgentSettings.getState()
  const next = { ...server, name: server.name.trim(), url: server.url.trim(), id }
  if (!validServer(next) || servers.some((item) => item.id !== id && item.name === next.name)) {
    return false
  }
  const existing = servers.find((item) => item.id === id)
  if (!existing && servers.length >= maxMcpServers) {
    return false
  }
  const previous = getMcpToken(id)
  if (existing && new URL(existing.url).origin !== new URL(next.url).origin && previous && token === previous) {
    return false
  }
  if (token !== previous) {
    await saveAndroidKey(`mcp:${id}`, token || null)
  }
  try {
    const latest = useAgentSettings.getState()
    persist({ ...latest, servers: existing ? latest.servers.map((item) => item.id === id ? next : item)
      : [...latest.servers, next] })
  } catch (error) {
    if (token !== previous) {
      await saveAndroidKey(`mcp:${id}`, previous || null)
    }
    throw error
  }
  if (existing) {await callAndroid('mcp.reset', { id }).catch(() => {})}
  return true
}

export const removeMcpServer = async (id: string) => {
  const token = getMcpToken(id)
  if (token) {
    await saveAndroidKey(`mcp:${id}`, null)
  }
  try {
    const state = useAgentSettings.getState()
    persist({ ...state, servers: state.servers.filter((server) => server.id !== id) })
    await callAndroid('mcp.reset', { id }).catch(() => {})
  } catch (error) {
    if (token) {
      await saveAndroidKey(`mcp:${id}`, token)
    }
    throw error
  }
}

export const getMcpServers = (workspace?: string) => useAgentSettings.getState().servers
  .filter((server) => !server.workspace || server.workspace === workspace)
  .map(({ id, name, url }) => ({ id, name, url, token: getMcpToken(id) || undefined }))
