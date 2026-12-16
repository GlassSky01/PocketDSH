import { useTranslate } from '../../i18n/index.js'
import { isAndroidApp } from '../../services/android/bridge.js'
import { getVisibleMessages } from '../../services/chat/branches.js'
import { controlGoal, resolveRecovery } from '../../services/chat/store.js'
import type { Session } from '../../services/chat/types.js'
import { ensureApiKey } from '../settings/settingsDialogState.js'
import styles from './TaskPanel.module.css'

export function TaskPanel({ session, streaming }: { session: Session; streaming: boolean }) {
  const t = useTranslate()
  if (!isAndroidApp) {return null}
  const last = getVisibleMessages(session).at(-1)
  const { id, goal } = session
  if (!streaming && last?.role === 'assistant' && last.recovery) {
    const { unknown } = last.recovery
    return (
      <section className={styles.task}>
        <strong>{t('recoverTitle')}</strong>
        {unknown.length > 0 && <details open><summary>{t('recoverUnknown')}</summary>
          <pre>{unknown.join('\n')}</pre></details>}
        <div>
          <button onClick={() => void resolveRecovery(id, false)}>{t('recoverDismiss')}</button>
          <button onClick={() => {if (ensureApiKey(id)) {void resolveRecovery(id, true)}}}>{t('recoverContinue')}</button>
        </div>
      </section>
    )
  }
  if (!goal) {return null}
  const active = goal.phase === 'active' && goal.activation === 'armed'
  const status = active ? 'goalActive' : goal.phase === 'complete' ? 'goalDone'
    : goal.phase === 'blocked' ? 'goalBlocked' : 'goalPaused'
  return (
    <details className={styles.task}>
      <summary>{t(status)} · {goal.roundsStarted}/{goal.maxGoalRounds} · {goal.objective}</summary>
      <p>{goal.objective}</p>
      {goal.blockedReason && <p>{goal.blockedReason.message}</p>}
      <div>
        {active && <button onClick={() => controlGoal(id, 'pause')}>{t('goalPause')}</button>}
        {!active && !streaming && goal.phase !== 'complete' && goal.roundsStarted < goal.maxGoalRounds &&
          <button onClick={() => {if (ensureApiKey(id)) {controlGoal(id, 'resume')}}}>{t('goalResume')}</button>}
        {!streaming && goal.phase !== 'complete' && <button onClick={() => controlGoal(id, 'complete')}>{t('goalFinish')}</button>}
        {!streaming && <button onClick={() => controlGoal(id, 'clear')}>{t('goalClear')}</button>}
      </div>
    </details>
  )
}
