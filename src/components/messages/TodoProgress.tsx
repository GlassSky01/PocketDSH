import { memo, useMemo } from 'react'
import { useTranslate } from '../../i18n/index.js'
import type { Message } from '../../services/chat/types.js'
import styles from './TodoProgress.module.css'

type Todo = { content: string; status: 'pending' | 'in_progress' | 'completed' }

// Only successful writes on the visible branch replace the list, including an explicit clear.
function latestWrite(messages: Message[]) {
  for (let i = messages.length - 1; i >= 0; i--) {
    const message = messages[i]
    if (message.role !== 'assistant' || message.stopReason === 'refusal') {continue}
    const write = message.toolResults?.findLast((tool) => tool.name === 'todo_write' && !tool.isError)
    if (write) {return write.input}
  }
  return undefined
}

function parseTodos(input: string): Todo[] {
  try {
    const value = JSON.parse(input)
    const items = Array.isArray(value) ? value : value.todos
    if (Array.isArray(items) && items.every((item) => typeof item?.content === 'string' &&
        ['pending', 'in_progress', 'completed'].includes(item.status))) {
      return items
    }
  } catch {
    // An imported log may contain only a preview of the tool arguments.
  }
  return []
}

export const TodoProgress = ({ messages }: { messages: Message[] }) => {
  const input = latestWrite(messages)
  return input ? <List input={input} /> : null
}

const List = memo(function List({ input }: { input: string }) {
  const t = useTranslate()
  const todos = useMemo(() => parseTodos(input), [input])
  if (!todos.length) {return null}
  const done = todos.filter((item) => item.status === 'completed').length
  return (
    <details className={styles.card} open={done < todos.length}>
      <summary>{t('todoProgress')} · {done}/{todos.length}</summary>
      <ul>
        {todos.map(({ content, status }, index) => (
          <li key={index} data-status={status}>
            <span>{status === 'completed' ? '✓' : status === 'in_progress' ? '◉' : '○'}</span>
            {content.trim()}
          </li>
        ))}
      </ul>
    </details>
  )
})
