import { useTranslate } from '../../i18n/index.js'
import clsx from 'clsx'
import { memo } from 'react'
import { IconWarningOutline16 } from '../base/icons.js'
import { describeReply } from '../../services/chat/describe.js'
import { canContinueReply } from '../../services/chat/reply.js'
import { continueReply } from '../../services/chat/store.js'
import { stopReadAloud } from '../../services/speech/readAloud.js'
import type { AssistantMessage as AssistantMessageType } from '../../services/chat/types.js'
import { openSettings } from '../settings/settingsDialogState.js'
import { Button } from '../base/Button.js'
import { Markdown } from '../markdown/Markdown.js'
import { SiteThumbnails } from '../search/SiteLogo.js'
import { toggleSearchPanel, useSearchPanel } from '../search/searchPanelState.js'
import { CopyButton } from './CopyButton.js'
import { ReadAloudButton } from './ReadAloudButton.js'
import { ReplyArea } from './ReplyArea.js'
import { ReplyToolbar } from './ReplyToolbar.js'
import { PresentedFiles } from './PresentedFiles.js'
import { ChangedFiles } from './ChangedFiles.js'
import { useReplyView } from './useReplyView.js'
import {
  BranchSwitcher,
  type MessageVersions,
  type SelectMessageVersion,
} from './BranchSwitcher.js'
import styles from './AssistantMessage.module.css'

const TOP_UP_URL = 'https://platform.deepseek.com/top_up'

export const AssistantMessage = memo(function AssistantMessage({
  sessionId,
  workspaceId,
  message,
  isLast,
  streaming,
  busy,
  now = Date.now(),
  versions,
  onSelectVersion,
}: {
  sessionId: string
  workspaceId?: string
  message: AssistantMessageType
  isLast: boolean
  streaming: boolean
  busy: boolean
  now?: number
  versions: MessageVersions
  onSelectVersion: SelectMessageVersion
}) {
  const t = useTranslate()
  const view = useReplyView(message, streaming)
  const panelEntry = useSearchPanel((state) => state.entry)
  const notice = streaming ? null : describeReply(message)
  // 安全拒绝：已下发的思考与正文按协议丢弃，只显示模板答复。
  const refused = message.stopReason === 'refusal'
  const hasReply = refused ? notice?.presentation === 'response' : view.steps.some((step) => step.type === 'text')
  const canContinue = isLast && canContinueReply(message)
  const responseText = [refused ? null : view.answerText, notice?.presentation === 'response' ? notice.text : null]
    .filter(Boolean)
    .join('\n\n')
  const copyText = responseText || notice?.text
  const showTurn = message.status === 'done' && hasReply
  const summaryEntry = `${message.id}-summary`
  return (
    <div className={styles.message} data-reply-message="">
      {refused ? null : (
        <ReplyArea
          message={message}
          view={view}
          streaming={streaming}
          isCurrent={isLast}
        />
      )}
      {notice?.presentation === 'response' ? (
        <Markdown
          className="ds-assistant-message-main-content"
          content={notice.text}
          loading={false}
          cacheKey={`${message.id}-template`}
          disableLink={false}
        />
      ) : notice ? (
        <div className={styles.notice}>
          <IconWarningOutline16 />
          <span>
            {notice.text}
            {notice.action === 'apiKey' ? (
              <>
                {' '}
                <button
                  type="button"
                  className={styles.noticeAction}
                  onClick={() => openSettings('models')}
                >
                  {t('changeApiKey')}
                </button>
              </>
            ) : null}
            {notice.action === 'topUp' ? (
              <>
                {' '}
                <a
                  className={styles.noticeAction}
                  href={TOP_UP_URL}
                  target="_blank"
                  rel="noreferrer"
                >
                  {t('topUp')}
                </a>
              </>
            ) : null}
          </span>
        </div>
      ) : null}
      {!streaming && !refused && view.searchResults.length > 0 ? (
        <div
          className={clsx(styles.summary, panelEntry === summaryEntry && styles.summaryActive)}
          onClick={() => toggleSearchPanel(summaryEntry, view.searchResults)}
        >
          <SiteThumbnails sources={view.searchResults} />
          <span>
            {t(
              view.searchResults.length === 1 ? 'messageSearchSummary' : 'messageSearchSummaries',
              { count: view.searchResults.length }
            )}
          </span>
        </div>
      ) : null}
      {!streaming && !refused && <ChangedFiles key={message.id} message={message} session={sessionId} workspace={workspaceId} />}
      {!streaming && !refused && message.toolResults?.length ? (
        <PresentedFiles key={'files-' + message.id} workspaceId={workspaceId} tools={message.toolResults} />
      ) : null}
      {!streaming && (versions.ids.length > 1 || showTurn || copyText || canContinue) ? (
        <div className={styles.footer}>
          <BranchSwitcher versions={versions} disabled={busy} onSelect={onSelectVersion} />
          {showTurn || copyText ? (
            <ReplyToolbar
              sessionId={sessionId}
              message={message}
              now={now}
              isLast={isLast}
              showTurn={showTurn}
              canFork={Boolean(view.answerText) || (refused && notice?.presentation === 'response')}
            >
              {copyText ? <CopyButton text={copyText} /> : null}
              {responseText && !refused ? <ReadAloudButton messageId={message.id} text={responseText} /> : null}
            </ReplyToolbar>
          ) : null}
          {canContinue ? (
            <Button variant="outlined" size="s" className={styles.continueButton} disabled={busy} onClick={() => {
              stopReadAloud()
              continueReply(sessionId, message.id)
            }}>{t('continueGenerating')}</Button>
          ) : null}
        </div>
      ) : null}
    </div>
  )
})
