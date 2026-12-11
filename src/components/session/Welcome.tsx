import { useIsMobile } from '../../app/viewport.js'
import { useTranslate } from '../../i18n/index.js'
import { ChatInput } from '../chatInput/ChatInput.js'
import { WorkspacePicker } from '../chatInput/WorkspacePicker.js'
import { MobileHeader } from './MobileHeader.js'
import styles from './Welcome.module.css'

export const Welcome = () => {
  const t = useTranslate()
  const isMobile = useIsMobile()
  return (
    <div className={styles.container}>
      {isMobile ? <MobileHeader showNewChat /> : null}
      <div className={styles.welcome}>
        <h1 className={styles.greeting}>{t('welcomeMessageChat250808')}</h1>
        <WorkspacePicker />
        <ChatInput sessionId={null} />
      </div>
    </div>
  )
}
