import { callAndroid } from '../../services/android/bridge.js'
import { showToast } from '../base/toastState.js'

export const revealWorkspaceFolder = (id: string) => {
  void callAndroid('workspace.open', { id }).catch(() =>
    showToast({ key: 'workspaceFilesFailed', type: 'error' })
  )
}
