import type { MessageParam } from './types.js'

/** Preserve tool result order and keep provider-only content off the chat completions route. */
export function openAIMessages(messages: MessageParam[]) {
  const result: Record<string, unknown>[] = []
  for (const { role, content } of messages) {
    if (role === 'latest_reminder') {continue}
    if (typeof content === 'string') {
      if (content) {result.push({ role, content })}
      continue
    }
    const text = content.flatMap((block) => block.type === 'text' ? [block.text] : []).join('\n')
    if (role === 'assistant') {
      const calls = content.flatMap((block) => block.type === 'tool_use' ? [{
        id: block.id, type: 'function', function: { name: block.name, arguments: JSON.stringify(block.input) },
      }] : [])
      if (calls.length) {
        result.push({ role, content: text || null, tool_calls: calls })
        continue
      }
    } else {
      for (const block of content) {
        if (block.type === 'tool_result') {
          result.push({ role: 'tool', tool_call_id: block.tool_use_id,
            content: block.is_error ? 'Tool reported an error:\n' + block.content : block.content })
        }
      }
    }
    if (text) {result.push({ role, content: text })}
  }
  return result
}
