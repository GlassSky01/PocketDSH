import { useEffect, useState } from 'react'
import { create } from 'zustand'
import { useTranslate } from '../../i18n/index.js'
import { callAndroid, isAndroidApp } from '../../services/android/bridge.js'
import { Button } from '../base/Button.js'
import { Modal } from '../base/Modal.js'
import styles from './ModelsSettings.module.css'

type Home = { path: string; ready: boolean; linked: boolean; shared: boolean }
const useHome = create<{ home?: Home; busy: boolean; failed: boolean }>(() => ({
  busy: false,
  failed: false,
}))
const dismissed = 'pocket-dsh:home-dismissed'

const update = async (action: 'status' | 'pick' | 'reset') => {
  const { busy, home } = useHome.getState()
  if (busy || !isAndroidApp) {
    return
  }
  useHome.setState({ busy: true, failed: false })
  try {
    const response =
      action === 'status' || (action === 'reset' && home?.shared)
        ? await callAndroid<Home>('globalHome.' + action, {})
        : await callAndroid<Home | { cancelled: true }>(
            'workspace.pickFolder',
            { id: 'global-home-parent', reset: action === 'reset' },
            null
          )
    if ('cancelled' in response) {
      return
    }
    useHome.setState({ home: response })
    if (response.ready || response.linked) {
      localStorage.setItem(dismissed, '1')
    }
  } catch {
    useHome.setState({ failed: true })
  } finally {
    useHome.setState({ busy: false })
  }
}

export const GlobalHomeSetup = () => {
  const t = useTranslate()
  const { home, busy, failed } = useHome()
  const [skip, setSkip] = useState(false)
  useEffect(() => {
    if (!isAndroidApp) {
      return
    }
    const refresh = () => {
      if (!document.hidden) {
        void update('status')
      }
    }
    refresh()
    document.addEventListener('visibilitychange', refresh)
    return () => document.removeEventListener('visibilitychange', refresh)
  }, [])
  if (skip || !home || home.ready || home.linked || localStorage.getItem(dismissed)) {
    return null
  }
  const close = () => {
    setSkip(true)
    localStorage.setItem(dismissed, '1')
  }
  return (
    <Modal
      title={t('homeSetup')}
      onClose={close}
      footer={
        <>
          <Button size="m" variant="outlined" onClick={close}>
            {t('homeLater')}
          </Button>
          <Button size="m" disabled={busy} onClick={() => void update('pick')}>
            {t('homeGrant')}
          </Button>
        </>
      }
    >
      <strong>{home.path}</strong>
      <p>{t('homeHelp')}</p>
      {failed && <p role="alert">{t('homeFailed')}</p>}
    </Modal>
  )
}

export const GlobalHomeSettings = () => {
  const t = useTranslate()
  const { home, busy, failed } = useHome()
  useEffect(() => {
    void update('status')
  }, [])
  return (
    <>
      <header className={styles.sectionHeader}>
        <h2>{t('homeFolder')}</h2>
        <p>{t('homeHint')}</p>
      </header>
      <div className={styles.rowCard}>
        {home && (
          <>
            <strong style={{ overflowWrap: 'anywhere' }}>{home.path}</strong>
            <span className={styles.caption}>
              {t(
                home.ready
                  ? 'homeReady'
                  : home.linked || home.shared
                    ? 'homeExpired'
                    : 'homeMissing'
              )}
            </span>
          </>
        )}
        {failed && <span role="alert">{t('homeFailed')}</span>}
        <div className={styles.rowActions} style={{ flexWrap: 'wrap' }}>
          <button
            className={styles.secondaryButton}
            disabled={busy}
            onClick={() => void update('pick')}
          >
            {t(home?.ready ? 'homeChange' : home?.linked ? 'homeRenew' : 'homeGrant')}
          </button>
          {home?.linked && (
            <button
              className={styles.secondaryButton}
              disabled={busy}
              onClick={() => void update('reset')}
            >
              {t('homeReset')}
            </button>
          )}
        </div>
      </div>
      {home?.ready && <GlobalInstructions key={home.path} />}
    </>
  )
}

type DocumentState = { text: string; identity: string; exists: boolean }

const GlobalInstructions = () => {
  const t = useTranslate()
  const [file, setFile] = useState<DocumentState>()
  const [draft, setDraft] = useState('')
  const [busy, setBusy] = useState(false)
  const [failed, setFailed] = useState(false)
  const edit = async () => {
    setBusy(true)
    setFailed(false)
    try {
      if (!file) {
        const current = await callAndroid<DocumentState>('globalHome.readInstructions', {})
        setFile(current)
        setDraft(current.text)
      } else {
        await callAndroid('globalHome.saveInstructions', { ...file, updated: draft })
        setFile(undefined)
      }
    } catch {
      setFailed(true)
    } finally {
      setBusy(false)
    }
  }
  return (
    <div className={styles.rowCard}>
      <strong>{t('agentGlobalInstructions')}</strong>
      <span className={styles.caption}>AGENTS.md</span>
      {file && (
        <textarea
          aria-label="AGENTS.md"
          rows={7}
          className={styles.promptTextarea}
          value={draft}
          disabled={busy}
          onChange={(event) => setDraft(event.target.value)}
        />
      )}
      {failed && <span role="alert">{t('homeEditFailed')}</span>}
      <div className={styles.rowActions}>
        <button
          className={styles.secondaryButton}
          disabled={busy || (!!file?.exists && file.text === draft)}
          onClick={() => void edit()}
        >
          {t(file ? 'presetSave' : 'presetEdit')}
        </button>
        {file && (
          <button
            className={styles.secondaryButton}
            disabled={busy}
            onClick={() => {
              setFile(undefined)
              setFailed(false)
            }}
          >
            {t('cancel')}
          </button>
        )}
      </div>
    </div>
  )
}
