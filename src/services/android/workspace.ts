import { createId } from '../../utils/id.js'
import { createWorkspace } from '../workspaceSettings.js'
import { callAndroid } from './bridge.js'

export const pickWorkspaceFolder = async () => {
  const id = createId()
  try {
    const result = await callAndroid<{ name: string } | { cancelled: true }>(
      'workspace.pickFolder', { id }, null
    )
    if ('cancelled' in result) {
      return 'cancelled'
    }
    try {
      createWorkspace(result.name, id)
      return 'added'
    } catch {
      await callAndroid('workspace.detachFolder', { id }).catch(() => {})
      return 'workspaceSaveFailed'
    }
  } catch {
    return 'workspaceChooseFolderFailed'
  }
}
