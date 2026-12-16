import clsx from 'clsx'
import { useEffect, useRef, useState, type FormEvent, type ReactNode } from 'react'
import { listProviderModels } from '../../services/api/modelProviders.js'
import {
  deepSeekProvider,
  defaultBaseURL,
  effectiveKey,
  removeProvider,
  saveProvider,
  useModelSettings,
  type ModelEntry,
  type ModelProvider,
  type ModelProtocol,
} from '../../services/modelSettings.js'
import { setApiKey, useSettings } from '../../services/settings.js'
import { createId } from '../../utils/id.js'
import {
  IconChevronDownOutline14,
  IconChevronRightOutline14,
  IconTrashOutline16,
} from '../base/icons.js'
import { Modal } from '../base/Modal.js'
import { enModels, zhModels } from './modelCopy.js'
import styles from './ModelsSettings.module.css'

type Copy = typeof zhModels
type DraftModel = Omit<ModelEntry, 'contextWindow' | 'maxTokens'> & {
  rowId: string
  contextWindow: string
  maxTokens: string
}
const asDraft = (model: ModelEntry): DraftModel => ({
  ...model,
  rowId: createId(),
  contextWindow: model.contextWindow?.toString() ?? '',
  maxTokens: model.maxTokens?.toString() ?? '',
})
const protocols = {
  'openai-completions': 'OpenAI Chat Completions',
  'anthropic-messages': 'Anthropic Messages',
} as const
const catalog: ModelProvider[] = [
  {
    id: 'openai',
    name: 'OpenAI',
    baseURL: 'https://api.openai.com/v1',
    protocol: 'openai-completions',
    apiKey: '',
    models: [{ id: 'gpt-5', name: '' }],
  },
  {
    id: 'anthropic',
    name: 'Anthropic',
    baseURL: 'https://api.anthropic.com',
    protocol: 'anthropic-messages',
    apiKey: '',
    models: [],
  },
  {
    id: 'kimi',
    name: 'Kimi',
    baseURL: 'https://api.moonshot.cn/v1',
    protocol: 'openai-completions',
    apiKey: '',
    models: [],
  },
  {
    id: 'deepseek-openai',
    name: 'DeepSeek (OpenAI)',
    baseURL: 'https://api.deepseek.com',
    protocol: 'openai-completions',
    apiKey: '',
    models: deepSeekProvider.models.map(({ id, name }) => ({ id, name })),
    deepSeekReasoning: true,
  },
]

const emptyProvider: ModelProvider = {
  id: '',
  name: '',
  baseURL: '',
  protocol: 'openai-completions',
  apiKey: '',
  models: [],
}

const capacity = (input: string) => {
  const match = /^(\d+(?:\.\d+)?)([km])?$/i.exec(input.trim())
  if (!match) {
    return undefined
  }
  const unit = match[2]?.toLowerCase()
  const value = Number(match[1]) * (unit === 'm' ? 1_000_000 : unit === 'k' ? 1000 : 1)
  return Number.isSafeInteger(value) && value > 0 ? value : undefined
}

const cleanURL = (input: string) => {
  try {
    const url = new URL(input.trim())
    return /^https?:$/.test(url.protocol) &&
      !url.username &&
      !url.password &&
      !url.search &&
      !url.hash
      ? url.href.replace(/\/$/, '')
      : null
  } catch {
    return null
  }
}

const Field = ({ label, children }: { label: string; children: ReactNode }) => (
  <label className={styles.field}>
    <span>{label}</span>
    {children}
  </label>
)

const ModelRow = ({
  model,
  copy,
  onChange,
  onRemove,
  onMove,
}: {
  model: DraftModel
  copy: Copy
  onChange: (patch: Partial<DraftModel>) => void
  onRemove: () => void
  onMove: (source: string, target: string, after: boolean) => void
}) => {
  const [open, setOpen] = useState(!model.id)
  return (
    <div
      className={styles.modelEntry}
      draggable={!open}
      onDragStart={(event) => {
        event.dataTransfer.effectAllowed = 'move'
        event.dataTransfer.setData('application/x-pocket-dsh-model', model.rowId)
      }}
      onDragOver={(event) => {
        if (event.dataTransfer.types.includes('application/x-pocket-dsh-model')) {
          event.preventDefault()
          event.dataTransfer.dropEffect = 'move'
        }
      }}
      onDrop={(event) => {
        const source = event.dataTransfer.getData('application/x-pocket-dsh-model')
        if (source) {
          event.preventDefault()
          const bounds = event.currentTarget.getBoundingClientRect()
          onMove(source, model.rowId, event.clientY > bounds.top + bounds.height / 2)
        }
      }}
    >
      <div className={styles.modelRow}>
        <button
          type="button"
          className={styles.modelSummary}
          aria-expanded={open}
          aria-label={`${copy.modelOptions}: ${model.id || copy.modelId}`}
          onClick={() => setOpen(!open)}
        >
          <span>{model.id || copy.modelId}</span>
          <span className={styles.caption}>{model.name}</span>
          <span className={styles.chevron} aria-hidden="true">
            {open ? <IconChevronDownOutline14 /> : <IconChevronRightOutline14 />}
          </span>
        </button>
        <button
          type="button"
          className={styles.iconButton}
          aria-label={`${copy.removeModel}: ${model.id || copy.modelId}`}
          onClick={onRemove}
        >
          <IconTrashOutline16 />
        </button>
      </div>
      {open ? (
        <div className={styles.modelFields}>
          <Field label={copy.modelId}>
            <input value={model.id} onChange={(e) => onChange({ id: e.target.value })} />
          </Field>
          <Field label={copy.name}>
            <input value={model.name} onChange={(e) => onChange({ name: e.target.value })} />
          </Field>
          <Field label={copy.context}>
            <input
              value={model.contextWindow}
              placeholder={copy.default}
              onChange={(e) => onChange({ contextWindow: e.target.value })}
            />
          </Field>
          <Field label={copy.maxTokens}>
            <input
              value={model.maxTokens}
              placeholder={copy.default}
              onChange={(e) => onChange({ maxTokens: e.target.value })}
            />
          </Field>
          <fieldset className={styles.modalities}>
            <legend>{copy.inputTypes}</legend>
            <label>
              <input type="checkbox" checked disabled /> {copy.text}
            </label>
            <label>
              <input
                type="checkbox"
                checked={model.image ?? false}
                onChange={(e) => onChange({ image: e.target.checked })}
              />{' '}
              {copy.image}
            </label>
          </fieldset>
        </div>
      ) : null}
    </div>
  )
}

const Candidates = ({
  models,
  current,
  copy,
  onClose,
  onApply,
}: {
  models: ModelEntry[]
  current: DraftModel[]
  copy: Copy
  onClose: () => void
  onApply: (models: ModelEntry[]) => void
}) => {
  const [query, setQuery] = useState('')
  const [selected, setSelected] = useState(() => new Set(current.map(({ id }) => id)))
  return (
    <Modal
      title={copy.fetchTitle}
      closable
      onClose={onClose}
      footer={
        <>
          <button type="button" className={styles.secondaryButton} onClick={onClose}>
            {copy.cancel}
          </button>
          <button
            type="button"
            className={styles.primaryButton}
            disabled={!models.some(({ id }) => selected.has(id))}
            onClick={() => onApply(models.filter(({ id }) => selected.has(id)))}
          >
            {copy.adopt}
          </button>
        </>
      }
    >
      <div className={styles.candidates}>
        <p>{copy.fetchDescription}</p>
        <input
          type="search"
          aria-label={copy.fetchSearch}
          placeholder={copy.fetchSearch}
          value={query}
          onChange={(e) => setQuery(e.target.value)}
        />
        <div className={styles.candidateList}>
          {models
            .filter(({ id, name }) =>
              `${id} ${name}`.toLowerCase().includes(query.trim().toLowerCase())
            )
            .map(({ id, name }) => (
              <label key={id}>
                <input
                  type="checkbox"
                  checked={selected.has(id)}
                  onChange={(e) => {
                    const next = new Set(selected)
                    if (e.target.checked) {
                      next.add(id)
                    } else {
                      next.delete(id)
                    }
                    setSelected(next)
                  }}
                />{' '}
                {name ? `${name} (${id})` : id}
              </label>
            ))}
        </div>
      </div>
    </Modal>
  )
}

const ProviderEditor = ({
  provider,
  creating,
  custom,
  copy,
  legacyKey,
  onClose,
  onSave,
}: {
  provider: ModelProvider
  creating: boolean
  custom: boolean
  copy: Copy
  legacyKey: string | null
  onClose: () => void
  onSave: (provider: ModelProvider, clearLegacyKey: boolean) => Promise<void>
}) => {
  const providers = useModelSettings((state) => state.providers)
  const [draft, setDraft] = useState(provider)
  const [models, setModels] = useState(() => provider.models.map(asDraft))
  const [key, setKey] = useState('')
  const [showKey, setShowKey] = useState(false)
  const [clearKey, setClearKey] = useState(false)
  const [retries, setRetries] = useState(provider.maxRetries?.toString() ?? '')
  const [failure, setFailure] = useState('')
  const [loading, setLoading] = useState(false)
  const [saving, setSaving] = useState(false)
  const [candidates, setCandidates] = useState<ModelEntry[] | null>(null)
  const controller = useRef<AbortController>()
  useEffect(() => () => controller.current?.abort(), [])
  const official = provider.protocol === 'deepseek'
  const storedKey = effectiveKey(provider, legacyKey)
  const enteredURL = draft.baseURL.trim() ? cleanURL(draft.baseURL) : official ? '' : null
  const baseURL = official && enteredURL === defaultBaseURL(provider) ? '' : enteredURL
  const keyChangedEndpoint = baseURL !== provider.baseURL && !!storedKey && !key.trim() && !clearKey
  const update = (patch: Partial<ModelProvider>) =>
    setDraft((current) => ({ ...current, ...patch }))
  const canRestore =
    official &&
    (models.length !== deepSeekProvider.models.length ||
      models.some((model, index) => {
        const builtin = deepSeekProvider.models[index]
        return (
          model.id !== builtin.id ||
          model.name !== builtin.name ||
          !!model.image !== !!builtin.image ||
          !!model.maxTokens ||
          !!model.contextWindow
        )
      }))

  const moveModel = (source: string, target: string, after: boolean) => {
    setModels((current) => {
      const model = current.find(({ rowId }) => rowId === source)
      if (!model || source === target) {
        return current
      }
      const next = current.filter(({ rowId }) => rowId !== source)
      const index = next.findIndex(({ rowId }) => rowId === target)
      if (index < 0) {
        return current
      }
      next.splice(index + Number(after), 0, model)
      return next
    })
  }

  const submit = async (event: FormEvent) => {
    event.preventDefault()
    if (saving) {
      return
    }
    const id = draft.id.trim()
    const ids = models.map((model) => model.id.trim())
    if (!/^[a-z][a-z0-9-]*$/.test(id)) {
      setFailure(copy.invalidId)
    } else if (creating && providers.some((existing) => existing.id === id)) {
      setFailure(copy.duplicateProvider)
    } else if (baseURL === null) {
      setFailure(copy.invalidURL)
    } else if (keyChangedEndpoint) {
      setFailure(copy.keyForEndpoint)
    } else if (!ids.length || ids.some((modelId) => !modelId) || new Set(ids).size !== ids.length) {
      setFailure(copy.invalidModels)
    } else if (
      models.some((model) =>
        [model.maxTokens, model.contextWindow].some((input) => input.trim() && !capacity(input))
      )
    ) {
      setFailure(copy.invalidCapacity)
    } else if (retries && (!/^\d+$/.test(retries) || Number(retries) > 10)) {
      setFailure(copy.invalidRetries)
    } else {
      setSaving(true)
      try {
        await onSave(
          {
            ...draft,
            id,
            name: draft.name.trim() || id,
            baseURL,
            apiKey: key.trim() || (clearKey ? '' : storedKey),
            maxRetries: retries ? Number(retries) : undefined,
            models: models.map((model) => ({
              id: model.id.trim(),
              name: model.name.trim(),
              image: model.image || undefined,
              maxTokens: capacity(model.maxTokens),
              contextWindow: capacity(model.contextWindow),
            })),
          },
          Boolean(official && legacyKey && (clearKey || key.trim() || baseURL === provider.baseURL))
        )
      } catch (error) {
        setFailure(error instanceof Error ? error.message : String(error))
      } finally {
        setSaving(false)
      }
    }
  }

  const fetchModels = async () => {
    if (baseURL === null || keyChangedEndpoint) {
      setFailure(baseURL === null ? copy.invalidURL : copy.keyForEndpoint)
      return
    }
    const abort = new AbortController()
    controller.current = abort
    setLoading(true)
    setFailure('')
    try {
      const result = await listProviderModels(
        { ...draft, baseURL },
        key.trim() || (clearKey ? '' : storedKey),
        abort.signal
      )
      const distinct = [
        ...new Map(
          [...result, ...models.filter(({ id }) => id)].map((model) => [model.id, model])
        ).values(),
      ]
      if (result.length) {
        setCandidates(distinct)
      } else {
        setFailure(copy.noModels)
      }
    } catch (error) {
      if (!abort.signal.aborted) {
        setFailure(error instanceof Error ? error.message : String(error))
      }
    } finally {
      if (!abort.signal.aborted) {
        setLoading(false)
      }
    }
  }

  const routeFields = (
    <div className={styles.fieldPair}>
      {!official && (custom || !creating) ? (
        <Field label={copy.protocol}>
          <select
            aria-label={copy.protocol}
            value={draft.protocol}
            onChange={(e) => update({ protocol: e.target.value as ModelProtocol })}
          >
            {Object.entries(protocols).map(([id, label]) => (
              <option key={id} value={id}>
                {label}
              </option>
            ))}
          </select>
        </Field>
      ) : null}
      <Field label={copy.baseURL}>
        <input
          value={draft.baseURL}
          placeholder={defaultBaseURL(draft) || 'https://gateway.example/v1'}
          onChange={(e) => update({ baseURL: e.target.value })}
        />
        {baseURL?.startsWith('http://') && <small role="status">{copy.httpWarning}</small>}
      </Field>
    </div>
  )
  return (
    <form className={styles.editor} onSubmit={submit}>
      {custom && creating ? (
        <div className={styles.fieldPair}>
          <Field label="Provider ID">
            <input
              value={draft.id}
              placeholder="acme-gateway"
              onChange={(e) => update({ id: e.target.value })}
            />
          </Field>
          <Field label={copy.name}>
            <input
              value={draft.name}
              placeholder={draft.id || copy.name}
              onChange={(e) => update({ name: e.target.value })}
            />
          </Field>
        </div>
      ) : null}
      {custom && creating ? routeFields : null}
      <div className={styles.keyField}>
        <Field label={copy.key}>
          <input
            type={showKey ? 'text' : 'password'}
            autoComplete="new-password"
            placeholder={storedKey && !clearKey ? '••••••••••••••••••••' : copy.keyInput}
            value={key}
            onChange={(e) => {
              setKey(e.target.value)
              setClearKey(false)
            }}
          />
        </Field>
        {key ? (
          <button
            type="button"
            className={styles.textAction}
            aria-pressed={showKey}
            onClick={() => setShowKey(!showKey)}
          >
            {showKey ? copy.keyHide : copy.keyReveal}
          </button>
        ) : null}
        {storedKey ? (
          <div className={clsx(styles.caption, !clearKey && !key && styles.savedKey)}>
            {clearKey ? copy.keyCleared : copy.keyKeep}{' '}
            <button
              className={styles.textAction}
              type="button"
              onClick={() => {
                setKey('')
                setClearKey(!clearKey)
              }}
            >
              {clearKey ? copy.cancel : copy.keyClear}
            </button>
          </div>
        ) : null}
      </div>
      <details className={clsx(styles.fold, styles.customized)} open={creating}>
        <summary>{copy.advanced}</summary>
        {custom && creating ? null : routeFields}
        {!official && !creating ? (
          <Field label={copy.name}>
            <input value={draft.name} onChange={(e) => update({ name: e.target.value })} />
          </Field>
        ) : null}
        <details className={styles.fold} open>
          <summary>{copy.models}</summary>
          {canRestore ? (
            <div className={styles.modelMeta}>
              <span className={styles.caption}>{copy.customized}</span>
              <button
                type="button"
                className={styles.textAction}
                onClick={() => setModels(deepSeekProvider.models.map(asDraft))}
              >
                {copy.restore}
              </button>
            </div>
          ) : null}
          <div className={styles.modelList}>
            {models.map((model) => (
              <ModelRow
                key={model.rowId}
                model={model}
                copy={copy}
                onMove={moveModel}
                onChange={(patch) =>
                  setModels((current) =>
                    current.map((item) =>
                      item.rowId === model.rowId ? { ...item, ...patch } : item
                    )
                  )
                }
                onRemove={() =>
                  setModels((current) => current.filter((item) => item.rowId !== model.rowId))
                }
              />
            ))}
          </div>
          <div className={styles.modelActions}>
            <button
              type="button"
              className={styles.addModelButton}
              onClick={() => setModels((current) => [...current, asDraft({ id: '', name: '' })])}
            >
              ＋ {copy.addModel}
            </button>
            <button
              type="button"
              className={styles.secondaryButton}
              disabled={loading}
              onClick={() => void fetchModels()}
            >
              {loading ? copy.fetching : copy.fetch}
            </button>
          </div>
        </details>
        <details className={styles.fold}>
          <summary>{copy.retry}</summary>
          <Field label={copy.maxRetries}>
            <input
              inputMode="numeric"
              value={retries}
              placeholder="0"
              onChange={(e) => setRetries(e.target.value)}
            />
          </Field>
          <p className={styles.caption}>{copy.retryHint}</p>
        </details>
      </details>
      {failure ? (
        <p className={styles.error} role="alert">
          {failure}
        </p>
      ) : null}
      <div className={styles.editorActions}>
        <button type="button" className={styles.secondaryButton} onClick={onClose}>
          {copy.cancel}
        </button>
        <button type="submit" className={styles.primaryButton} disabled={loading || saving}>
          {creating ? copy.create : copy.apply}
        </button>
      </div>
      {candidates ? (
        <Candidates
          models={candidates}
          current={models}
          copy={copy}
          onClose={() => setCandidates(null)}
          onApply={(selected) => {
            setModels(
              selected.map((item) => models.find(({ id }) => id === item.id) ?? asDraft(item))
            )
            setCandidates(null)
          }}
        />
      ) : null}
    </form>
  )
}

export const ModelsSettings = () => {
  const copy = useSettings((state) => state.locale) === 'zh-CN' ? zhModels : enModels
  const legacyKey = useSettings((state) => state.apiKey)
  const providers = useModelSettings((state) => state.providers)
  const [editing, setEditing] = useState<string | null>(null)
  const [adding, setAdding] = useState(false)
  const [addMode, setAddMode] = useState<'catalog' | 'custom'>('catalog')
  const [catalogId, setCatalogId] = useState('')
  const [deleting, setDeleting] = useState<ModelProvider | null>(null)
  const [notice, setNotice] = useState('')
  const [pageError, setPageError] = useState('')
  const available = catalog.filter(({ id }) => !providers.some((provider) => provider.id === id))
  const catalogProvider = available.find(({ id }) => id === catalogId) ?? available[0]
  const save = async (provider: ModelProvider, clearLegacyKey: boolean) => {
    await saveProvider(provider)
    if (clearLegacyKey) {
      await setApiKey(null)
    }
    setEditing(null)
    setAdding(false)
    setPageError('')
    setNotice(`${copy.saved} ${provider.name}`)
  }
  const withStorage = async (operation: () => Promise<void>) => {
    try {
      await operation()
      setPageError('')
    } catch (error) {
      setPageError(error instanceof Error ? error.message : String(error))
    }
  }
  return (
    <section className={styles.section}>
      <header className={styles.sectionHeader}>
        <h2>{copy.title}</h2>
        <p>{copy.intro}</p>
      </header>
      {notice ? (
        <p className={styles.notice} role="status">
          {notice}
        </p>
      ) : null}
      {pageError ? (
        <p className={styles.error} role="alert">
          {pageError}
        </p>
      ) : null}
      <ul className={styles.rows}>
        {providers.map((provider) => {
          const open = editing === provider.id && !adding
          const configured = !!effectiveKey(provider, legacyKey)
          const name = provider.id === deepSeekProvider.id ? 'DeepSeek' : provider.name
          return (
            <li key={provider.id} className={styles.rowCard}>
              <div className={styles.rowHead}>
                <div className={styles.rowIdentity}>
                  <strong>{name}</strong>
                  {provider.protocol !== 'deepseek' &&
                  !catalog.some(({ id }) => provider.id === id) ? (
                    <span className={styles.rowTag}>{copy.customTag}</span>
                  ) : null}
                  <span
                    className={clsx(styles.dot, configured && styles.configured)}
                    role="img"
                    aria-label={configured ? copy.configured : copy.missing}
                    title={configured ? copy.configured : copy.missing}
                  />
                </div>
                <div className={styles.rowActions}>
                  <button
                    type="button"
                    className={styles.secondaryButton}
                    aria-label={`${copy.edit} ${name}`}
                    aria-expanded={open}
                    onClick={() => {
                      setAdding(false)
                      setEditing(open ? null : provider.id)
                      setNotice('')
                    }}
                  >
                    {copy.edit}
                  </button>
                  {provider.id === deepSeekProvider.id ? null : (
                    <button
                      type="button"
                      className={styles.dangerButton}
                      aria-label={`${copy.remove} ${provider.name}`}
                      onClick={() => setDeleting(provider)}
                    >
                      {copy.remove}
                    </button>
                  )}
                </div>
              </div>
              {open ? (
                <div className={styles.rowCardOpen}>
                  <ProviderEditor
                    provider={provider}
                    creating={false}
                    custom={false}
                    copy={copy}
                    legacyKey={legacyKey}
                    onClose={() => setEditing(null)}
                    onSave={save}
                  />
                </div>
              ) : null}
            </li>
          )
        })}
      </ul>
      {adding ? (
        <div className={styles.rowCardOpen}>
          <div className={styles.addModes} role="group" aria-label={copy.add}>
            <button
              type="button"
              className={styles.secondaryButton}
              aria-pressed={addMode === 'catalog'}
              disabled={!available.length}
              onClick={() => setAddMode('catalog')}
            >
              {copy.catalog}
            </button>
            <button
              type="button"
              className={styles.secondaryButton}
              aria-pressed={addMode === 'custom'}
              onClick={() => setAddMode('custom')}
            >
              {copy.custom}
            </button>
          </div>
          <p className={styles.modeHint}>
            {addMode === 'catalog' ? copy.catalogHint : copy.customHint}
          </p>
          {catalogProvider ? (
            <div className={styles.catalogPanel} hidden={addMode !== 'catalog'}>
              <Field label={copy.provider}>
                <select
                  aria-label={copy.provider}
                  value={catalogProvider.id}
                  onChange={(e) => setCatalogId(e.target.value)}
                >
                  {available.map(({ id, name }) => (
                    <option key={id} value={id}>
                      {name}
                    </option>
                  ))}
                </select>
              </Field>
              <ProviderEditor
                key={catalogProvider.id}
                provider={catalogProvider}
                creating
                custom={false}
                copy={copy}
                legacyKey={null}
                onClose={() => setAdding(false)}
                onSave={save}
              />
            </div>
          ) : null}
          <div hidden={addMode !== 'custom'}>
            <ProviderEditor
              provider={emptyProvider}
              creating
              custom
              copy={copy}
              legacyKey={null}
              onClose={() => setAdding(false)}
              onSave={save}
            />
          </div>
        </div>
      ) : (
        <div>
          <button
            type="button"
            className={clsx(styles.secondaryButton, styles.addProvider)}
            onClick={() => {
              setNotice('')
              setEditing(null)
              setAdding(true)
              setAddMode(available.length ? 'catalog' : 'custom')
            }}
          >
            ＋ {copy.add}
          </button>
        </div>
      )}
      {deleting ? (
        <Modal
          title={`${copy.remove} ${deleting.name}`}
          closable
          onClose={() => setDeleting(null)}
          footer={
            <>
              <button
                className={styles.secondaryButton}
                type="button"
                onClick={() => setDeleting(null)}
              >
                {copy.cancel}
              </button>
              <button
                className={styles.dangerButton}
                type="button"
                onClick={() =>
                  void withStorage(async () => {
                    await removeProvider(deleting.id)
                    setDeleting(null)
                  })
                }
              >
                {copy.remove}
              </button>
            </>
          }
        >
          {copy.removeConfirm}
        </Modal>
      ) : null}
    </section>
  )
}
