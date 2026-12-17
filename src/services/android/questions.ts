import { create } from 'zustand'
import { callAndroid } from './bridge.js'

export type QuestionBatch = {
  token: string
  agent?: string
  approval?: { tool: string; arguments: Record<string, unknown> }
  questions: {
    id: string
    header?: string
    question: string
    options?: { label: string; description?: string }[]
    multi_select?: boolean
  }[]
}
type Answer = { id: string; selected: string[]; custom?: string }
type Pending = QuestionBatch & { request: string; answers: Answer[]; busy?: boolean; failed?: boolean }

export const useQuestions = create<Record<string, Pending | undefined>>(() => ({}))

export function syncQuestions(session: string, request: string, batch?: QuestionBatch) {
  const current = useQuestions.getState()[session]
  if (!batch) {
    if (current?.request === request) {useQuestions.setState({ [session]: undefined })}
  } else if (current?.token !== batch.token) {
    useQuestions.setState({ [session]: { ...batch, request, answers: batch.questions.map(({ id }) => ({ id, selected: [] })) } })
  }
}

export function editAnswer(session: string, index: number, answer: Answer) {
  const current = useQuestions.getState()[session]
  if (!current || current.busy) {return}
  const answers = current.answers.slice()
  answers[index] = answer
  useQuestions.setState({ [session]: { ...current, answers } })
}

export async function submitQuestions(session: string, expectedToken: string, skip: boolean) {
  const current = useQuestions.getState()[session]
  if (!current || current.busy || current.token !== expectedToken) {return}
  const { request, token, answers } = current
  useQuestions.setState({ [session]: { ...current, busy: true, failed: false } })
  try {
    if (current.approval) {
      await callAndroid('network.decide', { id: request, token, allow: !skip })
      return
    }
    await callAndroid('network.answer', {
      id: request, token, answers: skip ? answers.map(({ id }) => ({ id, selected: [] })) : answers,
    })
    // Keep the batch disabled until the stream poll confirms it has advanced.
  } catch {
    if (useQuestions.getState()[session]?.token === token) {
      useQuestions.setState({ [session]: { ...current, failed: true } })
    }
  }
}
