import { create } from 'zustand'
import { createId } from '../utils/id.js'

export const DEFAULT_WORKSPACE_ID = 'default'

export type Workspace = { id: string; name: string }
type WorkspaceSettings = { custom: Workspace[]; activeId: string }

const storageKey = 'pocket-dsh:workspaces.v1'
const defaults: WorkspaceSettings = { custom: [], activeId: DEFAULT_WORKSPACE_ID }

const read = (): WorkspaceSettings => {
  try {
    const saved = JSON.parse(localStorage.getItem(storageKey) ?? 'null') as WorkspaceSettings | null
    if (Array.isArray(saved?.custom)) {
      const custom = saved.custom.filter(
        (workspace) =>
          typeof workspace?.id === 'string' &&
          workspace.id !== DEFAULT_WORKSPACE_ID &&
          typeof workspace.name === 'string' &&
          workspace.name.trim()
      )
      const activeId = custom.some(({ id }) => id === saved.activeId)
        ? saved.activeId
        : DEFAULT_WORKSPACE_ID
      return { custom, activeId }
    }
  } catch {
    // Missing or invalid settings fall back to the default workspace.
  }
  return defaults
}

export const useWorkspaceSettings = create<WorkspaceSettings>(read)

const persist = (state: WorkspaceSettings) => {
  localStorage.setItem(storageKey, JSON.stringify(state))
  useWorkspaceSettings.setState(state)
}

export const createWorkspace = (name: string) => {
  const workspace = { id: createId(), name: name.trim() }
  const { custom } = useWorkspaceSettings.getState()
  persist({ custom: [...custom, workspace], activeId: workspace.id })
}

export const selectWorkspace = (id: string) => {
  const { custom, activeId } = useWorkspaceSettings.getState()
  if (
    id === activeId ||
    (id !== DEFAULT_WORKSPACE_ID && !custom.some((entry) => entry.id === id))
  ) {
    return false
  }
  persist({ custom, activeId: id })
  return true
}

export const renameWorkspace = (id: string, name: string) => {
  const { custom, activeId } = useWorkspaceSettings.getState()
  persist({
    custom: custom.map((workspace) =>
      workspace.id === id ? { id, name: name.trim() } : workspace
    ),
    activeId,
  })
}

/** 会话持有的旧工作区 ID 会由侧栏解析到默认工作区。 */
export const removeWorkspace = (id: string) => {
  const { custom, activeId } = useWorkspaceSettings.getState()
  persist({
    custom: custom.filter((workspace) => workspace.id !== id),
    activeId: activeId === id ? DEFAULT_WORKSPACE_ID : activeId,
  })
}
