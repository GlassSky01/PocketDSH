import { useTranslate } from '../../i18n/index.js'
import { editAnswer, submitQuestions, useQuestions } from '../../services/android/questions.js'
import { useChatStore } from '../../services/chat/store.js'
import styles from './QuestionPanel.module.css'

function BinaryWriteReview({ input }: { input: Record<string, unknown> }) {
  const t = useTranslate()
  const { file_path, offset, bytes, sha256, justification } = input
  return (
    <>
      <pre><bdi>{String(file_path)}</bdi></pre>
      {typeof justification === 'string' && <p>{justification}</p>}
      <p>{typeof offset === 'number'
        ? t('binaryWriteAt', { offset, size: Number(bytes) })
        : bytes === 0 ? t('binaryWriteEmpty') : t('binaryWriteReplace', { size: Number(bytes) })}</p>
      <small>SHA-256 · <bdi>{String(sha256)}</bdi></small>
    </>
  )
}

function FileRecoveryReview({ input }: { input: Record<string, unknown> }) {
  const t = useTranslate()
  const { path, previousBytes, folder } = input
  return (
    <>
      <pre><bdi>{String(path)}{folder === true ? '/' : ''}</bdi></pre>
      <p>{t('fileRecoveryHint')}</p>
      {folder !== true && typeof previousBytes === 'number' &&
        <p>{t('fileRecoveryOriginal', { size: previousBytes })}</p>}
      <small>{t('fileRecoveryDeferred')}</small>
    </>
  )
}

function ScheduleReview({ session, input }: { session: string; input: Record<string, unknown> }) {
  const t = useTranslate()
  const chat = useChatStore((state) => state.sessions.find(({ id }) => id === input.targetSessionId))
  const { action, title, prompt, rrule, scheduledAtLocal, status, target, targetSessionId } = input
  if (typeof title !== 'string' || typeof prompt !== 'string' || typeof rrule !== 'string' ||
      typeof scheduledAtLocal !== 'string' || !['session', 'new', 'new_once'].includes(String(target)) ||
      (target === 'session' && typeof targetSessionId !== 'string')) {
    return <pre>{JSON.stringify(input, null, 2)}</pre>
  }
  const other = target === 'session' && targetSessionId !== session
  return (
    <>
      <p><strong>{t(action === 'create' ? 'scheduleNew' : action === 'delete' ? 'delete' : 'scheduleEdit')}</strong> · <bdi>{title}</bdi></p>
      <p>{t('scheduleTarget')} · {t(target === 'new_once' ? 'scheduleSame' : target === 'new' ?
        'scheduleEach' : other ? 'scheduleOther' : 'scheduleHere')}
        {other && <> · <bdi>{chat?.title || String(targetSessionId)}</bdi></>}</p>
      <p>{t(status === 'active' ? 'scheduleActive' : status === 'ended' ? 'scheduleEnded' :
        'schedulePaused')} · {scheduledAtLocal.replace('T', ' ')}</p>
      <pre>{rrule}</pre>
      <strong>{t('schedulePrompt')}</strong>
      <pre>{prompt}</pre>
      <small>{t(action === 'delete' ? 'scheduleRemoveHint' : 'scheduleWarning')}</small>
    </>
  )
}

export function QuestionPanel({ session }: { session: string }) {
  const t = useTranslate()
  const batch = useQuestions((state) => state[session])
  if (!batch) {return null}
  if (batch.approval) {
    const recovery = batch.approval.tool === 'workspace_recovery'
    const binary = batch.approval.tool === 'write_binary'
    const goal = batch.approval.tool.endsWith('_goal')
    const shell = batch.approval.tool === 'android_shell'
    const scoped = shell && batch.approval.arguments.sandbox_permissions === 'workspace-write'
    const background = shell && batch.approval.arguments.run_in_background === true
    const schedule = batch.approval.tool.startsWith('schedule_')
    const title = binary ? t('processWriteBinary') : recovery ? t('fileRecoveryTitle') : schedule ? t('scheduleReview') : batch.approval.tool === 'session_send_message' ? t('sessionSendReview') :
      background ? t('shellBackgroundReview') : t(goal ? 'goalApprove' : shell ? 'shellReview' : 'fileApproval')
    return (
      <section className={styles.panel} key={batch.token} aria-label={title}>
        <div className={styles.approval}>
          <strong>{batch.agent && batch.agent + ' · '}{title}{!recovery && !binary && ' · ' + batch.approval.tool}</strong>
          {shell && <p>{t(scoped ? 'shellScopedReview' : 'shellWarning')}</p>}
          {shell && typeof batch.approval.arguments.justification === 'string' &&
            <p>{t(scoped ? 'agentFileWrite' : 'agentFullAccess')} · {batch.approval.arguments.justification}</p>}
          {scoped && Array.isArray(batch.approval.arguments.changes) &&
            <pre>{batch.approval.arguments.changes.join('\n')}</pre>}
          {scoped && JSON.stringify(batch.approval.arguments.variables ?? {}) !== '{}' &&
            <pre>{JSON.stringify(batch.approval.arguments.variables, null, 2)}</pre>}
          {binary ? <BinaryWriteReview input={batch.approval.arguments} /> :
          recovery ? <FileRecoveryReview input={batch.approval.arguments} /> :
          schedule ? <ScheduleReview session={session} input={batch.approval.arguments} /> :
          <pre>{shell ? String(batch.approval.arguments.directory) + '\n$ ' + String(batch.approval.arguments.command)
            : JSON.stringify(batch.approval.arguments, null, 2)}</pre>}
        </div>
        {batch.failed && <div role="alert">{t('askFailed')}</div>}
        <footer>
          <button type="button" disabled={batch.busy} onClick={() => void submitQuestions(session, batch.token, true)}>{t(recovery ? 'fileRecoveryPause' : 'fileReject')}</button>
          <button type="button" disabled={batch.busy} onClick={() => void submitQuestions(session, batch.token, false)}>{t(recovery ? 'fileRecoveryKeep' : 'fileAllow')}</button>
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
