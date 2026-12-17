import { useTranslate, type TranslationKey } from '../../i18n/index.js'
import clsx from 'clsx'
import { memo, useEffect, useId, useState, type ReactNode } from 'react'
import {
  IconBrowseOutline16,
  IconBrowseWarningOutline16,
  IconChevronDownOutline14,
  IconCheckedOutline14,
  IconCloseFill14,
  IconLinkOutline16,
  IconRightUpOutline14,
  IconSearchOutline16,
  IconSearchWarningOutline16,
} from '../base/icons.js'
import type { AssistantMessage } from '../../services/chat/types.js'
import {
  isDeepSearchKind,
  isImageSearchKind,
  type FindStep,
  type LocalToolStep,
  type OpenStep,
  type PageItem,
  type ReadLinkStep,
  type ReplyView,
  type SearchStep,
  type Source,
  type Step,
} from '../../services/chat/view.js'
import { useSettings } from '../../services/settings.js'
import { Tooltip } from '../base/Tooltip.js'
import { Markdown } from '../markdown/Markdown.js'
import { SiteThumbnails } from '../search/SiteLogo.js'
import { toggleSearchPanel, useSearchPanel } from '../search/searchPanelState.js'
import { ReasoningRow } from './ReasoningRow.js'
import { ContextInjectionRow } from './ContextInjectionRow.js'
import styles from './ReplyArea.module.css'

const toolLabels: Readonly<Record<string, TranslationKey>> = {
  web_search: 'processWebSearch',
  web_fetch: 'processWebFetch',
  get_workspace_location: 'processWorkspaceLocation',
  list_workspace_folder: 'processListFolder',
  create_workspace_folder: 'processCreateFolder',
  rename_workspace_folder: 'processRenameFolder',
  move_workspace_folder: 'processMoveFolder',
  list_workspace_files: 'processListFiles',
  read: 'processReadFile',
  read_binary: 'processReadBinary',
  write_binary: 'processWriteBinary',
  write: 'processWriteFile',
  edit: 'processEditFile',
  apply_patch: 'processPatch',
  glob: 'processListFiles',
  read_image: 'processReadImage',
  present: 'processPresent',
  android_shell: 'shellRun',
  job_list: 'jobList',
  job_output: 'jobOutput',
  job_kill: 'jobKill',
  get_goal: 'goalGet',
  create_goal: 'goalCreate',
  update_goal: 'goalUpdate',
  skill: 'processLoadSkill',
  ask_user_question: 'askUser',
  todo_write: 'processTodoWrite',
  grep: 'processSearchFiles',
  read_workspace_file: 'processReadFile',
  read_shared_file: 'processReadSharedFile',
  search_workspace_files: 'processSearchFiles',
  search_shared_files: 'processSearchSharedFiles',
  write_workspace_file: 'processWriteFile',
  delete_workspace_folder: 'processDeleteFolder',
  delete_workspace_file: 'processDeleteFile',
}

/** 仅在有多个搜索词时刷新轮播。 */
const useTicker = (active: boolean, interval: number) => {
  const [tick, setTick] = useState(0)
  useEffect(() => {
    if (!active) {
      return
    }
    const timer = setInterval(() => setTick((value) => value + 1), interval)
    return () => clearInterval(timer)
  }, [active, interval])
  return tick
}

const formatDuration = (ms: number, t: ReturnType<typeof useTranslate>) => {
  const seconds = Math.max(1, Math.floor(ms / 1000))
  return [
    seconds >= 3600 ? t('processHours', { count: Math.floor(seconds / 3600) }) : '',
    seconds >= 60 ? t('processMinutes', { count: Math.floor(seconds / 60) % 60 }) : '',
    t('processSeconds', { count: seconds % 60 }),
  ].filter(Boolean).join(' ')
}

const RunningStatus = ({ startedAt, hasOutput }: { startedAt?: number; hasOutput: boolean }) => {
  const t = useTranslate()
  const [now, setNow] = useState(Date.now)
  useEffect(() => {
    if (startedAt === undefined) {
      return
    }
    const timer = setInterval(() => setNow(Date.now()), 1000)
    return () => clearInterval(timer)
  }, [startedAt])
  return (
    <div className={styles.running} data-has-output={hasOutput || undefined}>
      <span className={styles.runningAnnouncement} role="status">{t('processRunning')}</span>
      <span aria-hidden="true" className={styles.shimmer}>
        {startedAt === undefined ? t('processRunning')
          : t('processRunningFor', { duration: formatDuration(now - startedAt, t) })}
      </span>
    </div>
  )
}

/** 按回复顺序展示正文、独立的思考行和工具步骤。 */
export const ReplyArea = memo(function ReplyArea({
  message,
  view,
  streaming,
  isCurrent,
}: {
  message: AssistantMessage
  view: ReplyView
  streaming: boolean
  isCurrent: boolean
}) {
  const t = useTranslate()
  const timing = useSettings((state) => state.processCollapseTiming)
  const foldedReplies = useSettings((state) => state.foldedReplies)
  const [expanded, setExpanded] = useState<boolean>()
  const settled = !streaming &&
    (message.status === 'done' || message.status === 'stopped' || message.status === 'error')
  const showHeader = settled && message.error?.kind !== 'upload'
  if (!streaming && !showHeader && view.steps.length === 0) {
    return null
  }
  const isProcess = (step: Step) => step.type !== 'text' || (foldedReplies === 'final' && !step.final)
  const foldable = settled && message.status === 'done' && view.steps.some(isProcess)
  const open = !foldable || (expanded ?? (timing === 'next-input' && isCurrent))
  const label = message.status === 'stopped' ? t('processStopped')
    : message.status === 'error' ? t('processFailed')
    : message.durationMs === undefined ? t('processTitle')
    : t('processWorkedFor', { duration: formatDuration(message.durationMs, t) })
  const reasoningActive = view.steps.some((step) => step.type === 'thinking' && step.running)
  return (
    <div className={styles.area}>
      {showHeader ? (
        <button
          key="process"
          type="button"
          className={styles.processToggle}
          disabled={!foldable}
          aria-expanded={foldable ? open : undefined}
          onClick={() => setExpanded(!open)}
        >
          <span>{label}</span>
          {foldable ? <IconChevronDownOutline14 /> : null}
        </button>
      ) : null}
      {view.steps.map((step, index) => (
        <div
          key={stepKey(step, index)}
          className={clsx(styles.step, step.type === 'text' && styles.prose)}
          hidden={!open && isProcess(step)}
          data-final-answer={step.type === 'text' && step.final || undefined}
        >
          <StepItem
            step={step}
            message={message}
            sources={view.sources}
            streaming={streaming}
            textLoading={streaming && !reasoningActive && index === view.steps.length - 1}
            nextStep={view.steps[index + 1]}
          />
        </div>
      ))}
      {streaming ? <RunningStatus key="running" startedAt={message.startedAt} hasOutput={view.steps.length > 0} /> : null}
    </div>
  )
})

const stepKey = (step: Step, index: number) =>
  step.type === 'thinking' || step.type === 'text' || step.type === 'search'
    ? step.key
    : step.type === 'pocketdsh_tool' ? `tool-${step.id}`
    : step.type === 'context' ? `context-${step.injection.id}` : `${step.type}-${index}`

const StepItem = ({
  step,
  message,
  sources,
  streaming,
  textLoading,
  nextStep,
}: {
  step: Step
  message: AssistantMessage
  sources: Source[]
  streaming: boolean
  textLoading: boolean
  nextStep?: Step
}) => {
  const endOfTools = !nextStep || nextStep.type === 'text' || nextStep.type === 'thinking' || nextStep.type === 'context'
  switch (step.type) {
    case 'context':
      return <ContextInjectionRow injection={step.injection} />
    case 'thinking':
      return <ReasoningRow key={message.id} step={step} cacheKey={`${message.id}-${step.key}`} />
    case 'text':
      return (
        <Markdown
          className="ds-assistant-message-main-content"
          content={step.markdown}
          loading={textLoading}
          cacheKey={`${message.id}-${step.key}`}
          disableLink={false}
          sources={sources}
        />
      )
    case 'search':
      return <SearchRow step={step} message={message} streaming={streaming} isLast={endOfTools} />
    case 'open':
      return <OpenRow step={step} sources={sources} isLast={endOfTools} />
    case 'find':
      return <FindRow step={step} isLast={endOfTools} />
    case 'read_link':
      return <ReadLinkRow step={step} isLast={endOfTools} />
    case 'pocketdsh_tool':
      return <LocalToolRow step={step} streaming={streaming} isLast={endOfTools} />
    default:
      return null
  }
}

const displayToolText = (value: string, shell = false) => {
  if (value.length > 16_384) {
    return value.slice(0, 16_384) + '\n…'
  }
  try {
    const data: unknown = JSON.parse(value)
    if (data !== null && typeof data === 'object') {
      if (shell && 'command' in data && typeof data.command === 'string') {
        const { command, ...details } = data
        return '$ ' + command + (Object.keys(details).length ? '\n' + JSON.stringify(details, null, 2) : '')
      }
      return JSON.stringify(data, null, 2)
    }
  } catch {
    // Plain text and partial arguments are displayed as received.
  }
  return value
}

const LocalToolRow = ({ step, streaming, isLast }: { step: LocalToolStep; streaming: boolean; isLast: boolean }) => {
  const t = useTranslate()
  const [open, setOpen] = useState(false)
  const id = useId()
  const input = step.result?.input ?? step.input
  const running = step.status === 'wip' && streaming
  const status = step.status === 'done' ? 'processToolDone'
    : step.status === 'failed' ? 'processToolFailed'
    : running ? 'processToolRunning' : 'processToolStopped'
  const label = Object.hasOwn(toolLabels, step.name) ? t(toolLabels[step.name]) : step.name.replaceAll('_', ' ')
  const heading = <>
    <span className={clsx(styles.intro, running && styles.shimmer)}>{t(status)}</span>
    <span className={styles.toolName} title={step.name}>{label}</span>
  </>
  return (
    <ToolRow
      icon={step.status === 'done' ? <IconCheckedOutline14 />
        : step.status === 'failed' ? <IconCloseFill14 /> : <IconBrowseOutline16 />}
      isLast={isLast}
    >
      {input !== undefined || step.result ? (
        <button className={styles.toolToggle} type="button" aria-expanded={open} aria-controls={id}
          onClick={() => setOpen((value) => !value)}>
          {heading}
          <IconChevronDownOutline14 />
        </button>
      ) : heading}
      {open ? (
        <dl id={id} className={styles.toolDetails}>
          {input === undefined ? null : <>
            <dt>{t('processToolInput')}</dt>
            <dd><pre tabIndex={0}>{displayToolText(input, step.name === 'android_shell')}</pre></dd>
          </>}
          {step.result ? <>
            {step.result.approval && <>
              <dt>{t(step.name.startsWith('schedule_') ? 'scheduleReview' :
                step.name === 'session_send_message' ? 'sessionSendReview' :
                step.name.endsWith('_goal') ? 'goalApprove' : step.name === 'android_shell' ? 'shellReview' : 'fileApproval')}</dt>
              <dd>{t(step.result.approval === 'approved' ? 'fileAllow' : 'fileReject')}</dd>
            </>}
            <dt>{t('processToolOutput')}</dt>
            <dd><pre tabIndex={0}>{(step.name === 'android_shell' ? step.result.output : displayToolText(step.result.output)) || t('processToolEmptyOutput')}</pre></dd>
          </> : null}
        </dl>
      ) : null}
    </ToolRow>
  )
}

/** 搜索：普通搜索为「已阅读 N 个网页」，边想边搜为「搜索到 N 个网页」，点击打开搜索结果 */
const SearchRow = ({
  step,
  message,
  streaming,
  isLast,
}: {
  step: SearchStep
  message: AssistantMessage
  streaming: boolean
  isLast: boolean
}) => {
  const t = useTranslate()
  const entry = useSearchPanel((state) => state.entry)
  const wip = step.status === 'wip'
  const tick = useTicker(wip && step.queries.length > 1, 2000)
  const count = step.results.length
  const clickable = !wip && count > 0
  const panelEntry = `${message.id}-search-${step.key}`
  const failed = step.status === 'failed'
  const interrupted = failed && !streaming && message.status === 'stopped'

  let body: ReactNode
  if (wip) {
    body =
      step.queries.length > 0 ? (
        <>
          <span className={styles.prefix}>{t('toolSearchIntro')}</span>
          <span className={styles.query} key={tick}>
            {step.queries[tick % step.queries.length]}
          </span>
        </>
      ) : (
        <span>{t(isImageSearchKind(step.kind) ? 'imageSearching' : 'messageSearching')}</span>
      )
  } else if (interrupted) {
    body = <span>{t('searchStopped')}</span>
  } else if (failed) {
    body = <span>{t('toolSearchFail')}</span>
  } else if (count === 0) {
    body = (
      <span>{t(isDeepSearchKind(step.kind) ? 'toolSearchNoResult' : 'messageSearchNoResult')}</span>
    )
  } else {
    const text = t(
      isDeepSearchKind(step.kind)
        ? count === 1
          ? 'toolSearch1Result'
          : 'toolSearchResults'
        : count === 1
          ? 'messageSearchResult'
          : 'messageSearchResults',
      { count }
    )
    body = (
      <>
        <span className={styles.summary}>{text}</span>
        <SiteThumbnails sources={step.results} />
      </>
    )
  }
  return (
    <div
      className={clsx(
        styles.row,
        !isLast && styles.withLine,
        clickable && styles.clickable,
        entry === panelEntry && styles.active
      )}
      onClick={clickable ? () => toggleSearchPanel(panelEntry, step.results) : undefined}
    >
      <span className={styles.rowIcon}>
        {failed ? <IconSearchWarningOutline16 /> : <IconSearchOutline16 />}
      </span>
      {body}
    </div>
  )
}

/** 工具行外壳：左侧图标，右侧可换行的内容 */
const ToolRow = ({
  icon,
  children,
  isLast,
}: {
  icon: ReactNode
  children: ReactNode
  isLast: boolean
}) => (
  <div className={clsx(styles.tool, !isLast && styles.withLine)}>
    <span className={clsx(styles.rowIcon, styles.toolIcon)}>{icon}</span>
    <div className={styles.toolBody}>{children}</div>
  </div>
)

const PageLink = ({ page, failedTip }: { page: PageItem; failedTip?: string }) => (
  <span
    className={clsx(
      styles.page,
      page.status === 'failed' || !page.url ? styles.pageFailed : styles.pageDone
    )}
  >
    {page.status === 'failed' ? (
      <Tooltip content={failedTip}>
        <span className={styles.pageText}>{page.title}</span>
      </Tooltip>
    ) : (
      <a className={styles.pageText} href={page.url} target="_blank" rel="noreferrer">
        {page.title}
      </a>
    )}
    <span className={styles.pageIcon}>
      <IconRightUpOutline14 />
    </span>
  </span>
)

/** 边想边搜打开的网页：「浏览 N 个页面」+ 最多 5 个页面 */
const OpenRow = ({
  step,
  sources,
  isLast,
}: {
  step: OpenStep
  sources: Source[]
  isLast: boolean
}) => {
  const t = useTranslate()
  const allFailed = step.pages.every((page) => page.status === 'failed')
  const count = step.pages.length
  const intro = t(count === 1 ? 'toolOpenOneIntro' : 'toolOpensIntro', { count })
  const panelEntry = `open-${step.pages[0]?.id}`
  return (
    <ToolRow
      icon={allFailed ? <IconBrowseWarningOutline16 /> : <IconBrowseOutline16 />}
      isLast={isLast}
    >
      {allFailed ? (
        t('toolOpenFail')
      ) : (
        <>
          <span className={styles.intro}>{intro}</span>
          {step.pages.slice(0, 5).map((page) => (
            <PageLink key={page.id} page={page} failedTip={t('toolOpenFailTooltip')} />
          ))}
          {count > 5 ? (
            <span
              className={styles.chip}
              onClick={() =>
                toggleSearchPanel(
                  panelEntry,
                  sources.filter((source) => step.pages.some((page) => page.url === source.url))
                )
              }
            >
              {t('toolOpenViewAll')}
            </span>
          ) : null}
        </>
      )}
    </ToolRow>
  )
}

/** 边想边搜的页内查找：「查找关键词」+ 关键词标签 */
const FindRow = ({ step, isLast }: { step: FindStep; isLast: boolean }) => {
  const t = useTranslate()
  const allFailed = step.patterns.every((item) => item.status === 'failed')
  return (
    <ToolRow
      icon={allFailed ? <IconBrowseWarningOutline16 /> : <IconBrowseOutline16 />}
      isLast={isLast}
    >
      {allFailed ? (
        t('toolFindFail')
      ) : (
        <>
          <span className={styles.intro}>{t('toolFindIntro')}</span>
          {step.patterns.map((item) => (
            <Tooltip
              key={item.id}
              content={item.status === 'failed' ? t('toolFindFailTooltip') : null}
            >
              <span className={clsx(styles.chip, item.status === 'failed' && styles.chipFailed)}>
                {item.status === 'wip' ? null : (
                  <span className={styles.chipIcon}>
                    {item.status === 'failed' ? <IconCloseFill14 /> : <IconCheckedOutline14 />}
                  </span>
                )}
                <span className={styles.chipText}>{item.pattern}</span>
              </span>
            </Tooltip>
          ))}
        </>
      )}
    </ToolRow>
  )
}

const ReadLinkRow = ({ step, isLast }: { step: ReadLinkStep; isLast: boolean }) => {
  const t = useTranslate()
  const running = step.links.some((link) => link.status === 'wip')
  const failed = step.links.every((link) => link.status === 'failed')
  return (
    <ToolRow icon={<IconLinkOutline16 />} isLast={isLast}>
      <span className={clsx(styles.intro, running && styles.shimmer)}>
        {t(running ? 'readingLink' : failed ? 'toolOpenFail' : 'processReadLinkDone')}
      </span>
      {step.links.map((link) => (
        <PageLink key={link.id} page={link} />
      ))}
    </ToolRow>
  )
}
