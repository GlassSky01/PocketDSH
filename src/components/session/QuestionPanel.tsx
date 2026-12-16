import { useTranslate } from '../../i18n/index.js'
import { editAnswer, submitQuestions, useQuestions } from '../../services/android/questions.js'
import styles from './QuestionPanel.module.css'

export function QuestionPanel({ session }: { session: string }) {
  const t = useTranslate()
  const batch = useQuestions((state) => state[session])
  if (!batch) {return null}
  const ready = batch.answers.some((answer) => answer.selected.length || answer.custom?.trim())
  return (
    <section className={styles.panel} key={batch.token} aria-label={t('askUser')}>
      {batch.questions.map((q, i) => {
        const answer = batch.answers[i]
        const { selected } = answer
        return (
          <fieldset key={q.id} disabled={batch.busy}>
            <legend>
              {q.header && <small>{q.header}</small>}
              {q.question} {q.multi_select && <small>({t('askMultiple')})</small>}
            </legend>
            {q.options?.map(({ label, description }) => (
              <label key={label}>
                <input type={q.multi_select ? 'checkbox' : 'radio'} name={batch.token + i}
                  checked={selected.includes(label)}
                  onChange={() => editAnswer(session, i, { ...answer, selected: !q.multi_select ? [label]
                    : selected.includes(label) ? selected.filter((item) => item !== label) : [...selected, label] })} />
                <span>{label}{description && <small>{description}</small>}</span>
              </label>
            ))}
            <textarea rows={1} aria-label={q.question} placeholder={t('askCustom')} value={answer.custom ?? ''}
              onChange={(event) => editAnswer(session, i, { ...answer, custom: event.target.value })} />
          </fieldset>
        )
      })}
      {batch.failed && <div role="alert">{t('askFailed')}</div>}
      <footer>
        <button type="button" disabled={batch.busy} onClick={() => void submitQuestions(session, true)}>{t('askSkip')}</button>
        <button type="button" disabled={!ready || batch.busy} onClick={() => void submitQuestions(session, false)}>{t('askSubmit')}</button>
      </footer>
    </section>
  )
}
