// Adapted from DeepSeek Harness dsh-v0.2.2-rc.5. MIT license, see LICENSE.
import { useId, useState } from 'react'
import { useTranslate } from '../../i18n/index.js'
import type { ThinkingStep } from '../../services/chat/view.js'
import { IconChevronDownOutline14, IconThinkOutline16 } from '../base/icons.js'
import { Markdown } from '../markdown/Markdown.js'
import styles from './ReasoningRow.module.css'
import './thinking.markdown.css'

/** Preview advances only when the first line of a new paragraph has finished. */
const latestCompletedFirstLine = (text: string) => {
  let preview = ''
  let start = 0
  const breaks = /\r?\n(?:[\t ]*\r?\n)+/g
  for (const paragraphBreak of text.matchAll(breaks)) {
    const line = text.slice(start, text.indexOf('\n', start)).trim()
    if (line) {
      preview = line
    }
    start = paragraphBreak.index + paragraphBreak[0].length
  }
  const newline = text.indexOf('\n', start)
  return newline === -1 ? preview : text.slice(start, newline).trim() || preview
}

export const ReasoningRow = ({ step, cacheKey }: { step: ThinkingStep; cacheKey: string }) => {
  const t = useTranslate()
  const [expanded, setExpanded] = useState(false)
  const bodyId = useId()
  const { text, running } = step
  const title = t('messageThink')
  const preview = expanded
    ? ''
    : (running ? latestCompletedFirstLine(text) : text.split('\n', 1)[0]).replaceAll('**', '')
  const renderLabel = (decorative = false) => (
    <>
      <span className={styles.title} data-shimmer-text={decorative ? title : undefined}>
        {decorative ? null : title}
      </span>
      {preview === '' ? null : (
        <>
          <span className={styles.separator} />
          <span className={styles.preview} data-shimmer-text={decorative ? preview : undefined}>
            {decorative ? null : preview}
          </span>
        </>
      )}
    </>
  )

  return (
    <div className={styles.root} data-running={running || undefined}>
      <button
        type="button"
        className={styles.row}
        aria-expanded={expanded}
        aria-controls={expanded ? bodyId : undefined}
        aria-description={running ? t('messageThinking') : undefined}
        onClick={() => setExpanded((value) => !value)}
      >
        <span className={styles.leading} aria-hidden="true">
          {expanded ? <IconChevronDownOutline14 /> : (
            <>
              <span className={styles.icon}><IconThinkOutline16 /></span>
              <span className={styles.hoverChevron}><IconChevronDownOutline14 /></span>
            </>
          )}
        </span>
        <span className={styles.label}>
          <span className={styles.labelContent}>{renderLabel()}</span>
          {running ? (
            <span className={styles.shimmer} aria-hidden="true">
              <span className={styles.sweep}>
                <span className={styles.highlight}>{renderLabel(true)}</span>
              </span>
            </span>
          ) : null}
        </span>
      </button>
      {expanded ? (
        <div id={bodyId} className={`${styles.body} ds-think-content`}>
          <Markdown content={text} loading={running} cacheKey={cacheKey} disableLink />
        </div>
      ) : null}
    </div>
  )
}
