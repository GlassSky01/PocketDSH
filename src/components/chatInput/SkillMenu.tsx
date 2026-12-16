import { useEffect, useState } from 'react'
import { callAndroid } from '../../services/android/bridge.js'
import { useTranslate } from '../../i18n/index.js'
import styles from './ChatInput.module.css'

type Entry = { name: string; description: string; directory: string }

export function SkillMenu({ workspace, text, select }: {
  workspace?: string; text: string; select: (text: string) => void
}) {
  const t = useTranslate()
  const query = /(?:^|\s)\/([a-z0-9-]*)$/.exec(text)?.[1]
  const open = query !== undefined
  const [items, setItems] = useState<Entry[]>([])
  const [failed, setFailed] = useState(false)
  useEffect(() => {
    if (!open) {return}
    let disposed = false
    let timer: number | undefined
    const refresh = async () => {
      try {
        const list = await callAndroid<Entry[]>('skills.list', { id: workspace })
        if (!disposed) {setItems(list); setFailed(false)}
      } catch {
        if (!disposed) {setItems([]); setFailed(true)}
      } finally {
        if (!disposed) {timer = window.setTimeout(refresh, 5000)}
      }
    }
    setItems([])
    void refresh()
    return () => {disposed = true; window.clearTimeout(timer)}
  }, [workspace, open])
  if (query === undefined) {return null}
  const matches = items.filter((item) => item.name.startsWith(query))
  const prefix = text.slice(0, text.length - query.length)
  return (
    <div className={styles.skills} aria-label={t('skillMenu')}>
      {failed && <small>{t('skillsError')}</small>}
      {prefix === '/' && 'goal'.startsWith(query) &&
        <button type="button" onClick={() => select('/goal ')}><strong>/goal</strong>{t('goalHelp')}</button>}
      {matches.map(({ name, description, directory }) => (
        <button type="button" key={name} onClick={() => select(prefix + name + ' ')}>
          <strong>/{name}</strong>{description}<small>{directory}</small>
        </button>
      ))}
    </div>
  )
}
