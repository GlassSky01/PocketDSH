import { useId, useLayoutEffect, useState } from 'react'
import { createPortal } from 'react-dom'
import { useTranslate } from '../../i18n/index.js'
import {
  deepSeekEfforts,
  modelReasoningEffort,
  resolveModel,
  useModelSettings,
  type ModelSelection,
} from '../../services/modelSettings.js'
import { setSessionModel, useChatStore } from '../../services/chat/store.js'
import { useSettings } from '../../services/settings.js'
import { useAnchoredPosition, useDismiss } from '../base/anchored.js'
import {
  IconCheckOutline16,
  IconChevronDownOutline14,
  IconChevronRightOutline14,
} from '../base/icons.js'
import { openSettings } from '../settings/settingsDialogState.js'
import composerStyles from './ChatInput.module.css'
import styles from './ModelPicker.module.css'

type Pane = 'root' | 'model' | 'effort'
const effortNames = { off: 'Off', low: 'Low', high: 'High', max: 'Max' } as const

export const ModelPicker = ({ sessionId }: { sessionId: string | null }) => {
  const t = useTranslate()
  const models = useModelSettings()
  const savedSelection = useChatStore((state) =>
    sessionId === null ? undefined : state.sessionCache[sessionId]?.modelSelection
  )
  const legacyThinking = useSettings((state) => state.thinking)
  const route = resolveModel(models, savedSelection)
  const effort = modelReasoningEffort(route, legacyThinking)
  const modelName = route.model.name || route.model.id
  const [pane, setPane] = useState<Pane | null>(null)
  const [error, setError] = useState(false)
  const menuId = useId()
  const open = pane !== null
  const { anchorRef, floatingRef, position } = useAnchoredPosition<
    HTMLButtonElement,
    HTMLDivElement
  >(open, {
    side: 'top',
    align: 'end',
    offset: 8,
    maxHeight: 360,
    maxWidth: 320,
    minSpace: 145,
    measureKey: pane,
  })
  const placed = position !== null

  useLayoutEffect(() => {
    if (pane && placed) {
      floatingRef.current?.querySelector<HTMLButtonElement>('button:not(:disabled)')?.focus({ preventScroll: true })
    }
  }, [pane, placed, floatingRef])

  const close = () => {
    setPane(null)
    anchorRef.current?.focus({ preventScroll: true })
  }

  const goBack = () => {
    if (pane === 'root') {
      close()
    } else {
      setPane('root')
    }
  }
  useDismiss(open, [anchorRef, floatingRef], () => setPane(null), { onBack: goBack })

  const pick = (selection: ModelSelection) => {
    try {
      setSessionModel(sessionId, selection)
      close()
    } catch {
      setError(true)
    }
  }

  return (
    <>
      <button
        type="button"
        ref={anchorRef}
        className={`${composerStyles.toggle} ${styles.trigger}`}
        aria-label={`${t('modelPickerSelect')}: ${modelName}${effort ? `, ${effortNames[effort]}` : ''}`}
        aria-haspopup="dialog"
        aria-expanded={open}
        aria-controls={open ? menuId : undefined}
        title={modelName}
        onClick={() => {
          setError(false)
          setPane(open ? null : 'root')
        }}
      >
        <span className={styles.triggerLabel}>{modelName}</span>
        {effort ? <span className={styles.triggerEffort}>{effortNames[effort]}</span> : null}
        <span className={styles.triggerChevron}>
          <IconChevronDownOutline14 />
        </span>
      </button>
      {pane
        ? createPortal(
            <div
              ref={floatingRef}
              id={menuId}
              className={styles.popup}
              style={position ?? undefined}
              role="dialog"
              aria-label={t('modelPickerMenu')}
              onKeyDown={(event) => {
                if (event.key === 'Escape') {
                  event.stopPropagation()
                  goBack()
                }
              }}
            >
              {pane === 'root' ? (
                <>
                  <button type="button" className={styles.row} onClick={() => setPane('model')}>
                    <span>{t('modelPickerModel')}</span>
                    <span className={styles.value}>{modelName}</span>
                    <IconChevronRightOutline14 />
                  </button>
                  <button
                    type="button"
                    className={styles.row}
                    disabled={effort === undefined}
                    title={effort === undefined ? t('modelPickerNoEffort') : undefined}
                    onClick={() => setPane('effort')}
                  >
                    <span>{t('modelPickerEffort')}</span>
                    <span className={styles.value}>{effort ? effortNames[effort] : '—'}</span>
                    <IconChevronRightOutline14 />
                  </button>
                  <div className={styles.row}>
                    <span>{t('modelPickerTeam')}</span>
                    <button
                      type="button"
                      role="switch"
                      aria-checked="false"
                      disabled
                      className={styles.teamSwitch}
                      aria-label={t('modelPickerTeam')}
                      title={t('modelPickerTeamUnavailable')}
                    />
                  </div>
                </>
              ) : (
                <>
                  <button
                    type="button"
                    className={styles.back}
                    onClick={() => setPane('root')}
                    aria-label={t('modelPickerBack')}
                  >
                    <IconChevronRightOutline14 />{' '}
                    {pane === 'model' ? t('modelPickerModel') : t('modelPickerEffort')}
                  </button>
                  {pane === 'model' ? (
                    <>
                      {models.providers.map((provider) => (
                        <div
                          key={provider.id}
                          className={styles.group}
                          role="group"
                          aria-label={provider.name}
                        >
                          <div className={styles.groupTitle}>{provider.name}</div>
                          {provider.models.map((model) => {
                            const selected =
                              route.provider.id === provider.id && route.model.id === model.id
                            return (
                              <button
                                type="button"
                                className={styles.row}
                                key={model.id}
                                aria-pressed={selected}
                                onClick={() =>
                                  pick(
                                    selected
                                      ? route.selection
                                      : { providerId: provider.id, modelId: model.id }
                                  )
                                }
                              >
                                <span className={styles.optionLabel}>{model.name || model.id}</span>
                                {selected ? <IconCheckOutline16 /> : null}
                              </button>
                            )
                          })}
                        </div>
                      ))}
                      <button
                        type="button"
                        className={styles.manage}
                        onClick={() => {
                          setPane(null)
                          openSettings('models')
                        }}
                      >
                        {t('modelPickerManage')}
                      </button>
                    </>
                  ) : (
                    deepSeekEfforts.map((value) => (
                      <button
                        type="button"
                        key={value}
                        className={styles.row}
                        aria-pressed={effort === value}
                        onClick={() => pick({ ...route.selection, reasoningEffort: value })}
                      >
                        <span>{effortNames[value]}</span>
                        {effort === value ? <IconCheckOutline16 /> : null}
                      </button>
                    ))
                  )}
                </>
              )}
              {error ? (
                <p className={styles.error} role="alert">
                  {t('modelPickerSaveFailed')}
                </p>
              ) : null}
            </div>,
            document.body
          )
        : null}
    </>
  )
}
