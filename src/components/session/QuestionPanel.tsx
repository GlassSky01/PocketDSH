import { useTranslate } from '../../i18n/index.js'
import { editAnswer, submitQuestions, useQuestions } from '../../services/android/questions.js'
import styles from './QuestionPanel.module.css'

export function QuestionPanel({ session }: { session: string }) {
  const t = useTranslate()
  const batch = useQuestions((state) => state[session])
  if (!batch) {return null}
  if (batch.approval) {
    const goal = batch.approval.tool.endsWith('_goal')
    const shell = batch.approval.tool === 'android_shell'
    const scoped = shell && batch.approval.arguments.sandbox_permissions === 'workspace-write'
    const background = shell && batch.approval.arguments.run_in_background === true
    const schedule = batch.approval.tool.startsWith('schedule_')
    const title = schedule ? t('scheduleReview') : batch.approval.tool === 'session_send_message' ? t('sessionSendReview') :
      background ? t('shellBackgroundReview') : t(goal ? 'goalApprove' : shell ? 'shellReview' : 'fileApproval')
    return (
      <section className={styles.panel} key={batch.token} aria-label={title}>
        <div className={styles.approval}>
          <strong>{batch.agent && batch.agent + ' · '}{title} · {batch.approval.tool}</strong>
          {schedule && <p>{t('scheduleWarning')}</p>}
          {shell && <p>{t(scoped ? 'shellScopedReview' : 'shellWarning')}</p>}
          {shell && typeof batch.approval.arguments.justification === 'string' &&
            <p>{t(scoped ? 'agentFileWrite' : 'agentFullAccess')} · {batch.approval.arguments.justification}</p>}
          {scoped && Array.isArray(batch.approval.arguments.changes) &&
            <pre>{batch.approval.arguments.changes.join('\n')}</pre>}
          {scoped && JSON.stringify(batch.approval.arguments.variables ?? {}) !== '{}' &&
            <pre>{JSON.stringify(batch.approval.arguments.variables, null, 2)}</pre>}
          <pre>{shell ? String(batch.approval.arguments.directory) + '\n$ ' + String(batch.approval.arguments.command)
            : JSON.stringify(batch.approval.arguments, null, 2)}</pre>
        </div>
        {batch.failed && <div role="alert">{t('askFailed')}</div>}
        <footer>
          <button type="button" disabled={batch.busy} onClick={() => void submitQuestions(session, batch.token, true)}>{t('fileReject')}</button>
          <button type="button" disabled={batch.busy} onClick={() => void submitQuestions(session, batch.token, false)}>{t('fileAllow')}</button>
        </footer>
      </section>
    )
  }
  const ready = batch.answers.some((answer) => answer.selected.length || answer.custom?.trim())
  return (
    <section className={styles.panel} key={batch.token} aria-label={t('askUser')}>
      {batch.agent && <strong>{batch.agent}</strong>}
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
        <button type="button" disabled={batch.busy} onClick={() => void submitQuestions(session, batch.token, true)}>{t('askSkip')}</button>
        <button type="button" disabled={!ready || batch.busy} onClick={() => void submitQuestions(session, batch.token, false)}>{t('askSubmit')}</button>
      </footer>
    </section>
  )
}
