// Disclosure and context forms adapted from DeepSeek Harness dsh-v0.2.2-rc.5 (MIT).
import { memo, useId, useState } from 'react'
import { useTranslate } from '../../i18n/index.js'
import type { ContextInjection } from '../../services/api/types.js'
import { IconBrowseOutline16, IconChevronDownOutline14, IconContextInjectionOutline16 } from '../base/icons.js'
import row from './ReasoningRow.module.css'
import styles from './ContextInjectionRow.module.css'

const records = (value: unknown): Record<string, unknown>[] => Array.isArray(value)
  ? value.filter((entry) => entry && typeof entry === 'object' && !Array.isArray(entry)) : []
const label = (value: unknown) => typeof value === 'string' ? value : ''
const bounded = (value: string) => value.length > 16_384 ? value.slice(0, 16_384) + '…' : value
const names = (value: unknown, key: string) => [...new Set(records(value).map((item) => label(item[key])).filter(Boolean))]

export const ContextInjectionRow = memo(function ContextInjectionRow({ injection }: { injection: ContextInjection }) {
  const t = useTranslate()
  const [open, setOpen] = useState(false)
  const id = useId()
  const { source, text } = injection
  const recall = source.kind === 'session-reference'
  const notice = source.kind === 'agent-message' ? 'contextAgentMessage' :
    source.kind === 'subagent-settled' ? 'contextAgentResult' :
    source.kind === 'workflow-notice' ? 'contextWorkflowResult' : undefined
  const changes = records(source.changes).filter(({ path, action }) => label(path) &&
    (action === 'set' || action === 'replace' || action === 'remove'))
  const sections = records(source.sections).filter((entry) => label(entry.name) && typeof entry.text === 'string')
  const entries = records(source.entries).filter((entry) => label(entry.name) && typeof entry.description === 'string')
  const tools = records(source.blocks)
  const toolChange = !text && tools.length > 0 && tools.every(({ type, toolName }) =>
    (type === 'tool-addition' || type === 'tool-removal') && label(toolName))
  const single = toolChange && tools.length === 1 ? tools[0] : undefined
  const producer = toolChange ? '' : (recall ? names(source.references, 'label').join(', ')
    : source.kind === 'agent-instructions' ? names(changes, 'path').join(', ')
    : source.kind === 'skill-invocation' ? label(source.name)
    : notice ? label(source.sender) || label(source.senderSessionId) : '') || source.kind
  const cleared = source.kind === 'runtime-context' && source.form === 'snapshot' &&
    Array.isArray(source.sections) && source.sections.length === 0
  const summary = cleared ? t('contextRuntimeCleared') : source.form === 'notice' ? label(source.summary) : ''
  const title = single ? t(single.type === 'tool-addition' ? 'contextToolAdded' : 'contextToolRemoved', {
    name: label(single.toolName),
  }) : t(toolChange ? 'contextToolsUpdated' : recall ? 'contextRecall' : notice ?? 'contextInjection')
  const added = tools.filter(({ type }) => type === 'tool-addition').map(({ toolName }) => label(toolName))
  const removed = tools.filter(({ type }) => type === 'tool-removal').map(({ toolName }) => label(toolName))
  const snapshot = source.form === 'snapshot' && sections.length > 0
  const catalog = source.form === 'catalog' && Array.isArray(source.entries) && entries.length === source.entries.length
  const renderHeader = () => (
    <>
      <span className={row.leading} aria-hidden="true">
        {open ? <IconChevronDownOutline14 /> : <>
          <span className={row.icon}>{toolChange ? <IconBrowseOutline16 /> : <IconContextInjectionOutline16 />}</span>
          {single ? null : <span className={row.hoverChevron}><IconChevronDownOutline14 /></span>}
        </>}
      </span>
      <span className={row.labelContent}>
        <span className={row.title}>{title}</span>
        {producer ? <><span className={row.separator} aria-hidden="true" />
          <span className={row.preview} data-context-source>{producer}</span></> : null}
        {summary ? <><span className={row.separator} aria-hidden="true" />
          <span className={row.preview}>{summary}</span></> : null}
      </span>
    </>
  )
  return (
    <div className={styles.root} data-context-injection>
      {single ? <div className={`${row.row} ${styles.static}`}>{renderHeader()}</div> :
        <button type="button" className={`${row.row} ${styles.header}`} aria-expanded={open} aria-controls={id}
          onClick={() => setOpen(!open)}>{renderHeader()}</button>}
      {open ? <div id={id} className={styles.body} data-context-injection-body data-context-form={label(source.form) || undefined}>
        {toolChange ? <>
          {added.length ? <div>{t('contextToolAdded', { name: added.join(', ') })}</div> : null}
          {removed.length ? <div>{t('contextToolRemoved', { name: removed.join(', ') })}</div> : null}
        </> : snapshot ? <>
          <p>{t('contextSnapshotSupersedes')}</p>
          <dl className={styles.sections}>
            {sections.slice(0, 128).map((section, index) => <div key={index}>
              <dt>{label(section.name)}</dt>
              <dd>{bounded(label(section.text))}</dd>
            </div>)}
          </dl>
        </> : catalog ? <>
          {source.update ? <p>{t('contextCatalogSupersedes')}</p> : null}
          <dl className={styles.sections}>{entries.slice(0, 128).map((entry, index) => <div key={index}>
            <dt>{label(entry.name)}</dt><dd>{bounded(label(entry.description))}</dd>
          </div>)}</dl>
        </> : <>
          {source.form === 'instructions' && changes.length ? <ul className={styles.files}>
            {changes.slice(0, 128).map(({ path, action, digest }, index) => <li key={index} title={label(digest)}>
              {label(path)} <span>{t(action === 'remove' ? 'contextInstructionRemoved' : source.baseline
                ? 'contextInstructionLoaded' : action === 'replace' ? 'contextInstructionUpdated' : 'contextInstructionAdded')}</span>
            </li>)}
          </ul> : null}
          {source.form === 'relay' && label(source.senderSessionId)
            ? <p>{label(source.senderSessionId)}</p> : null}
          {recall && names(source.references, 'label').length ? <p>{producer}</p> : null}
          {text ? <pre>{bounded(text)}</pre> : null}
          {tools.length ? <pre>{bounded(JSON.stringify(tools, null, 2))}</pre> : null}
        </>}
      </div> : null}
    </div>
  )
})
