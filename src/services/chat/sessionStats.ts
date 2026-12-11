import { type resolveModel, supportsDeepSeekChatExtras } from '../modelSettings.js'
import type { MessageUsage } from '../api/types.js'
import { getVisibleMessages } from './branches.js'
import { contextPolicy, estimateContextMessages, textTokens } from './contextCompaction.js'
import { addUsage, promptTokens } from './tokenUsage.js'
import type { Session } from './types.js'

// Fold the entire stored session, including earlier reply versions that incurred usage.
export const getSessionStats = (session: Session) => {
  const turns = new Set<string>()
  let userId: string | undefined
  let steps = 0
  let llmMs = 0
  let toolMs = 0
  let ttftMs = 0
  let ttftSteps = 0
  let decodeMs = 0
  let decodeTokens = 0
  let usage: MessageUsage | undefined
  for (const message of session.messages) {
    if (message.role === 'user') {
      userId = message.id
      continue
    }
    const settled = message.status !== 'pending' && message.status !== 'streaming'
    const count = message.stepMetrics?.length || message.assistantStepStarts?.length ||
      (settled && (message.blocks.length || message.usage || message.durationMs !== undefined) ? 1 : 0)
    if (count) {
      turns.add(message.parentId ?? userId ?? message.id)
      steps += count
    }
    usage = addUsage(addUsage(usage, message.earlierUsage), settled ? message.usage : undefined)
    toolMs += message.toolMs ?? 0
    for (const block of message.blocks) {
      if (block.type === 'pocketdsh_tool') {
        toolMs += block.durationMs ?? 0
      }
    }
    if (!message.stepMetrics?.length) {
      if (count === 1 && message.durationMs !== undefined && message.toolMs === undefined &&
        !message.blocks.some((block) => block.type === 'pocketdsh_tool')) {
        llmMs += message.durationMs
      }
      continue
    }
    for (const step of message.stepMetrics) {
      llmMs += step.llmMs ?? 0
      if (step.ttftMs !== undefined) {
        ttftMs += step.ttftMs
        ttftSteps++
      }
      if (step.decodeMs !== undefined && step.outputTokens !== undefined) {
        decodeMs += step.decodeMs
        decodeTokens += step.outputTokens
      }
    }
  }
  return { turns: turns.size, steps, llmMs, toolMs, ttftMs, ttftSteps, decodeMs, decodeTokens, usage }
}

export const getSessionContext = (session: Session, system: string, route: ReturnType<typeof resolveModel>) => {
  const path = getVisibleMessages(session)
  const supportsFiles = supportsDeepSeekChatExtras(route.provider, route.model.id)
  let replyIndex = path.length
  for (const message of path.slice().reverse()) {
    replyIndex--
    if (message.role !== 'assistant' || message.status === 'pending' || message.status === 'streaming') {
      continue
    }
    const stepSample = message.stepMetrics?.findLast((step) => step.promptTokens !== undefined)
    const sample = stepSample?.promptTokens
      ?? (message.usage && !message.stepMetrics?.length ? promptTokens(message.usage) : undefined)
    if (sample === undefined) {
      continue
    }
    const question = path[replyIndex - 1]
    const baseline = message.contextSample?.messageTokens ?? estimateContextMessages(
      path.slice(0, replyIndex - 1), supportsFiles, undefined,
      question?.role === 'user' ? question : undefined
    )
    const conversation = estimateContextMessages(path, supportsFiles, session.contextSummary)
    const systemTokens = message.contextSample?.systemTokens ?? textTokens(system)
    const tools = stepSample?.toolDefinitionTokens ?? message.contextSample?.toolTokens ?? 0
    // The provider's last prompt is the anchor. Reprice only the conversation surface since then.
    const used = Math.max(0, sample + conversation - baseline)
    const capacity = session.modelSelection || route.model.contextWindow ? contextPolicy(route.model).window
      : message.contextSample?.window ?? contextPolicy(route.model).window
    const percent = Math.min(100, Math.round(used / capacity * 100))
    return { used, capacity, percent, breakdown: [systemTokens, tools, conversation] }
  }
  return undefined
}
