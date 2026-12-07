import clsx from 'clsx'
import { useId, useRef, useState } from 'react'
import { useTranslate } from '../../i18n/index.js'
import {
  officialPreset,
  removePreset,
  savePreset,
  selectPreset,
  usePresetSettings,
  type PromptPreset,
} from '../../services/presetSettings.js'
import { Modal } from '../base/Modal.js'
import { showToast } from '../base/toastState.js'
import styles from './ModelsSettings.module.css'

const addingPreset = 'add'

const presetTitle = (prompt: string) => {
  const firstLine = prompt
    .trimStart()
    .split(/\r?\n/, 1)[0]
    .replace(/^#{1,6}\s+/, '')
    .trim()
  const characters = Array.from(firstLine)
  return characters.length > 48 ? `${characters.slice(0, 48).join('')}…` : firstLine
}

export const PresetsSettings = () => {
  const t = useTranslate()
  const custom = usePresetSettings((state) => state.custom)
  const activeId = usePresetSettings((state) => state.activeId)
  const radioGroup = useId()
  const [openId, setOpenId] = useState<string | null>(null)
  const [deleting, setDeleting] = useState<PromptPreset | null>(null)
  const withStorage = (operation: () => void) => {
    try {
      operation()
    } catch {
      showToast({ type: 'error', key: 'presetSaveFailed' })
    }
  }
  const save = (prompt: string, id?: string) =>
    withStorage(() => {
      savePreset(prompt, id)
      setOpenId(null)
    })

  return (
    <section className={styles.section}>
      <header className={styles.sectionHeader}>
        <h2>{t('settingDialogAsidePresetsOptionLabel')}</h2>
      </header>
      <ul className={styles.rows}>
        {[officialPreset, ...custom].map((preset) => {
          const official = preset.id === officialPreset.id
          const open = preset.id === openId
          const name = official ? t('presetOfficial') : presetTitle(preset.prompt)
          const action = t(official ? 'presetView' : 'presetEdit')
          return (
            <li key={preset.id} className={styles.rowCard}>
              <div className={styles.rowHead}>
                <label className={clsx(styles.rowIdentity, styles.presetChoice)}>
                  <input
                    type="radio"
                    name={radioGroup}
                    checked={preset.id === activeId}
                    onChange={() => withStorage(() => selectPreset(preset.id))}
                  />
                  <strong title={name}>{name}</strong>
                </label>
                <div className={styles.rowActions}>
                  <button
                    type="button"
                    className={styles.secondaryButton}
                    aria-label={`${action} ${name}`}
                    aria-expanded={open}
                    onClick={() => setOpenId(open ? null : preset.id)}
                  >
                    {action}
                  </button>
                  {official ? null : (
                    <button
                      type="button"
                      className={styles.dangerButton}
                      aria-label={`${t('delete')} ${name}`}
                      onClick={() => setDeleting(preset)}
                    >
                      {t('delete')}
                    </button>
                  )}
                </div>
              </div>
              {open ? (
                <div className={styles.rowCardOpen}>
                  <PresetEditor
                    initialPrompt={preset.prompt}
                    readOnly={official}
                    onClose={() => setOpenId(null)}
                    onSave={(prompt) => save(prompt, preset.id)}
                  />
                </div>
              ) : null}
            </li>
          )
        })}
      </ul>
      {openId === addingPreset ? (
        <div className={styles.rowCardOpen}>
          <PresetEditor onClose={() => setOpenId(null)} onSave={save} />
        </div>
      ) : (
        <button
          type="button"
          className={clsx(styles.secondaryButton, styles.addProvider)}
          onClick={() => setOpenId(addingPreset)}
        >
          <span aria-hidden>＋ </span>
          {t('presetAdd')}
        </button>
      )}
      {deleting ? (
        <Modal
          title={`${t('delete')} ${presetTitle(deleting.prompt)}`}
          closable
          onClose={() => setDeleting(null)}
          footer={
            <>
              <button
                type="button"
                className={styles.secondaryButton}
                onClick={() => setDeleting(null)}
              >
                {t('cancel')}
              </button>
              <button
                type="button"
                className={styles.dangerButton}
                onClick={() =>
                  withStorage(() => {
                    removePreset(deleting.id)
                    setDeleting(null)
                    setOpenId((id) => (id === deleting.id ? null : id))
                  })
                }
              >
                {t('delete')}
              </button>
            </>
          }
        >
          {t('presetDeleteConfirm')}
        </Modal>
      ) : null}
    </section>
  )
}

const PresetEditor = ({
  initialPrompt = '',
  readOnly = false,
  onClose,
  onSave,
}: {
  initialPrompt?: string
  readOnly?: boolean
  onClose: () => void
  onSave: (prompt: string) => void
}) => {
  const t = useTranslate()
  const promptId = useId()
  const fileInput = useRef<HTMLInputElement>(null)
  const [prompt, setPrompt] = useState(initialPrompt)
  const [importing, setImporting] = useState(false)
  const importPrompt = async (file: File) => {
    setImporting(true)
    try {
      if (!/\.(md|markdown)$/i.test(file.name)) {
        throw new Error('Expected a Markdown file')
      }
      setPrompt(await file.text())
    } catch {
      showToast({ type: 'error', key: 'presetImportFailed' })
    } finally {
      setImporting(false)
    }
  }

  return (
    <form
      className={styles.editor}
      onSubmit={(event) => {
        event.preventDefault()
        if (!readOnly && !importing && prompt.trim()) {
          onSave(prompt)
        }
      }}
    >
      <div className={styles.field}>
        <div className={styles.fieldHeading}>
          <label htmlFor={promptId}>{t('presetSystemPrompt')}</label>
          {readOnly ? null : (
            <>
              <button
                type="button"
                className={styles.secondaryButton}
                disabled={importing}
                onClick={() => fileInput.current?.click()}
              >
                {t('presetImport')}
              </button>
              <input
                ref={fileInput}
                type="file"
                accept=".md,.markdown"
                hidden
                onChange={(event) => {
                  const file = event.currentTarget.files?.[0]
                  event.currentTarget.value = ''
                  if (file) {
                    void importPrompt(file)
                  }
                }}
              />
            </>
          )}
        </div>
        <textarea
          id={promptId}
          className={styles.promptTextarea}
          value={prompt}
          readOnly={readOnly || importing}
          onChange={(event) => setPrompt(event.currentTarget.value)}
          rows={7}
        />
      </div>
      <div className={styles.editorActions}>
        <button type="button" className={styles.secondaryButton} onClick={onClose}>
          {t(readOnly ? 'close' : 'cancel')}
        </button>
        {readOnly ? null : (
          <button
            type="submit"
            className={styles.primaryButton}
            disabled={importing || !prompt.trim()}
          >
            {t('presetSave')}
          </button>
        )}
      </div>
    </form>
  )
}
