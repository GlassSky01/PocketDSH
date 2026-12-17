import clsx from 'clsx'
import { useId, useRef, useState } from 'react'
import { useTranslate } from '../../i18n/index.js'
import {
  officialPreset,
  removePreset,
  savePreset,
  nextPresetTitle,
  usePresetSettings,
  type PromptPreset,
} from '../../services/presetSettings.js'
import { Modal } from '../base/Modal.js'
import { showToast } from '../base/toastState.js'
import styles from './ModelsSettings.module.css'

const addingPreset = 'add'

export const PresetsSettings = () => {
  const t = useTranslate()
  const custom = usePresetSettings((state) => state.custom)
  const [openId, setOpenId] = useState<string | null>(null)
  const [deleting, setDeleting] = useState<PromptPreset | null>(null)
  const withStorage = (operation: () => void) => {
    try {
      operation()
    } catch {
      showToast({ type: 'error', key: 'presetSaveFailed' })
    }
  }
  const save = (title: string, prompt: string, id?: string) =>
    withStorage(() => {
      savePreset(title, prompt, id)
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
          const name = official ? t('presetOfficial') : preset.title
          const action = t(official ? 'presetView' : 'presetEdit')
          return (
            <li key={preset.id} className={styles.rowCard}>
              <div className={styles.rowHead}>
                <div className={styles.rowIdentity}>
                  <strong title={name}>{name}</strong>
                </div>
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
                    initialTitle={name}
                    initialPrompt={preset.prompt}
                    readOnly={official}
                    onClose={() => setOpenId(null)}
                    onSave={(title, prompt) => save(title, prompt, preset.id)}
                  />
                </div>
              ) : null}
            </li>
          )
        })}
      </ul>
      {openId === addingPreset ? (
        <div className={styles.rowCardOpen}>
          <PresetEditor initialTitle={nextPresetTitle(custom)} onClose={() => setOpenId(null)} onSave={save} />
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
          title={`${t('delete')} ${deleting.title}`}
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
  initialTitle,
  initialPrompt = '',
  readOnly = false,
  onClose,
  onSave,
}: {
  initialTitle: string
  initialPrompt?: string
  readOnly?: boolean
  onClose: () => void
  onSave: (title: string, prompt: string) => void
}) => {
  const t = useTranslate()
  const promptId = useId()
  const fileInput = useRef<HTMLInputElement>(null)
  const [title, setTitle] = useState(initialTitle)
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
        if (!readOnly && !importing && title.trim() && prompt.trim()) {
          onSave(title, prompt)
        }
      }}
    >
      <label className={styles.field}>
        <span>{t('presetTitle')}</span>
        <input value={title} readOnly={readOnly} required onChange={(event) => setTitle(event.currentTarget.value)} />
      </label>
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
            disabled={importing || !title.trim() || !prompt.trim()}
          >
            {t('presetSave')}
          </button>
        )}
      </div>
    </form>
  )
}
