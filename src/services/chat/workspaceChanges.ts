import type { WorkspaceFileChange } from '../api/types.js'
import type { AssistantMessage } from './types.js'

export const sortedChanges = (message: AssistantMessage) => {
  const files = new Map<string, WorkspaceFileChange>()
  const positions = new Map(message.blocks.flatMap((block, i) =>
    block.type === 'pocketdsh_tool' ? [[block.id, i] as const] : []))
  const batches = (message.toolResults ?? []).map((tool) => ({
    index: positions.get(tool.activityId ?? '') ?? message.blocks.length,
    changes: tool.workspaceChanges ?? (tool.workspaceChange && !tool.isError ? [tool.workspaceChange] : []),
  }))
  for (const context of message.contextInjections ?? []) {
    if (context.workspaceChanges) {batches.push({ index: context.beforeBlock - 0.5, changes: context.workspaceChanges })}
  }
  for (const { changes } of batches.sort((a, b) => a.index - b.index)) {
    for (const change of changes) {
      if (change.state === 'unchanged') {
        files.delete(change.path)
      } else {
        files.set(change.path, change)
      }
    }
  }
  return [...files.values()].sort((left, right) => left.path < right.path ? -1 : Number(left.path > right.path))
}
