import type { MessageUsage } from '../api/types.js'

export const promptTokens = (usage: MessageUsage) =>
  usage.input_tokens + usage.cache_read_input_tokens + usage.cache_creation_input_tokens

// Adapted from the DeepSeek Harness token formatter. MIT license, see LICENSE.
export const compactTokens = (value: number) => {
  if (value < 1_000) {
    return String(value)
  }
  const millions = value >= 1_000_000
  const scaled = value / (millions ? 1_000_000 : 1_000)
  return `${scaled >= 100 ? Math.round(scaled) : Math.round(scaled * 10) / 10}${millions ? 'M' : 'K'}`
}

export const addUsage = (left?: MessageUsage, right?: MessageUsage): MessageUsage | undefined =>
  left && right ? {
    input_tokens: left.input_tokens + right.input_tokens,
    cache_read_input_tokens: left.cache_read_input_tokens + right.cache_read_input_tokens,
    cache_creation_input_tokens: left.cache_creation_input_tokens + right.cache_creation_input_tokens,
    output_tokens: left.output_tokens + right.output_tokens,
  } : left ?? right
