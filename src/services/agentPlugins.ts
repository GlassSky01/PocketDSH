import { create } from 'zustand'

export type AgentRole = 'main' | 'subagent' | 'team' | 'workflow'
type Tool = { name: string; description: string; inputSchema: Record<string, unknown>; body: string }
export type Plugin = {
  id: string
  version: 1
  scopes: AgentRole[]
  order?: number
  prompt?: string
  runtime?: string
  tools?: Tool[]
}
export type InstalledPlugin = { plugin: Plugin; enabled: boolean; workspace?: string }
type Settings = { plugins: InstalledPlugin[] }
const storage = 'pocket-dsh:plugins.v1'
export const maxPlugins = 8
export const maxPluginSize = 65536
const roles = new Set(['main', 'subagent', 'team', 'workflow'])
const schemaTypes = new Set(['object','array','string','number','integer','boolean','null'])
const fields = new Set(['type','description','properties','required','additionalProperties','items','enum','const',
  'oneOf','title','default'])
const record = (value: unknown): value is Record<string, unknown> =>
  !!value && typeof value === 'object' && !Array.isArray(value)
const text = (value: unknown, max: number) =>
  typeof value === 'string' && !!value.trim() && value.length <= max

const validSchema = (root: Record<string, unknown>) => {
  let remaining = 256
  const check = (node: unknown, depth: number): boolean => {
    if (depth > 12 || --remaining < 0 || !record(node) || !Object.keys(node).every((key) => fields.has(key))) {return false}
    if ('type' in node && (typeof node.type !== 'string' || !schemaTypes.has(node.type))) {return false}
    if ('additionalProperties' in node && typeof node.additionalProperties !== 'boolean') {return false}
    if ('properties' in node && (!record(node.properties) ||
      !Object.values(node.properties).every((field) => check(field, depth + 1)))) {return false}
    if ('required' in node && (!Array.isArray(node.required) || !node.required.every((key) => typeof key === 'string'))) {
      return false
    }
    if ('items' in node && !check(node.items, depth + 1)) {return false}
    if ('enum' in node && (!Array.isArray(node.enum) || !node.enum.length || node.enum.length > 128)) {return false}
    return !('oneOf' in node) || (Array.isArray(node.oneOf) && node.oneOf.length > 0 &&
      node.oneOf.length <= 32 && node.oneOf.every((choice) => check(choice, depth + 1)))
  }
  return root.type === 'object' && JSON.stringify(root).length <= 16384 && check(root, 0)
}

export const parsePlugin = (raw: string): Plugin | null => {
  try {
    if (raw.length > maxPluginSize) {return null}
    const value: unknown = JSON.parse(raw)
    if (!record(value) || !Object.keys(value).every((key) =>
      ['id','version','scopes','order','prompt','runtime','tools'].includes(key)) ||
      value.version !== 1 || typeof value.id !== 'string' || !/^[a-z][a-z0-9_-]{0,19}$/.test(value.id) ||
      !Array.isArray(value.scopes) || !value.scopes.length || !value.scopes.every((scope) => roles.has(scope)) ||
      value.scopes.length !== new Set(value.scopes).size ||
      ('order' in value && (typeof value.order !== 'number' || !Number.isInteger(value.order) || Math.abs(value.order) > 1000)) ||
      ('prompt' in value && !text(value.prompt,8192)) || ('runtime' in value && !text(value.runtime,4096))) {return null}
    if ('tools' in value) {
      if (!Array.isArray(value.tools) || value.tools.length > 8) {return null}
      const seen = new Set<string>()
      for (const tool of value.tools) {
        if (!record(tool) || !Object.keys(tool).every((key) => ['name','description','inputSchema','body'].includes(key)) ||
          typeof tool.name !== 'string' || !/^[a-zA-Z][a-zA-Z0-9_-]{0,31}$/.test(tool.name) || seen.has(tool.name) ||
          !text(tool.description,2048) || !text(tool.body,16384) ||
          !record(tool.inputSchema) || !validSchema(tool.inputSchema)) {return null}
        seen.add(tool.name)
      }
    }
    if (!value.prompt && !value.runtime && !(Array.isArray(value.tools) && value.tools.length)) {return null}
    return value as Plugin
  } catch {return null}
}

const read = (): Settings => {
  const plugins: InstalledPlugin[] = []
  try {
    const items = JSON.parse(localStorage.getItem(storage) || '[]') as unknown
    if (Array.isArray(items)) {
      for (const entry of items) {
        if (!record(entry) || ('workspace' in entry && !text(entry.workspace,512))) {continue}
        const plugin = parsePlugin(JSON.stringify(entry.plugin))
        if (plugin && !plugins.some((item) => item.plugin.id === plugin.id)) {
          plugins.push({ plugin, enabled: entry.enabled === true, workspace: entry.workspace as string | undefined })
          if (plugins.length === maxPlugins) {break}
        }
      }
    }
  } catch {return { plugins: [] }}
  return {plugins}
}

export const usePlugins = create<Settings>(read)
export const setPlugin = (previous: string | null, next?: InstalledPlugin) => {
  const items = usePlugins.getState().plugins
  if (previous && !items.some((entry) => entry.plugin.id === previous)) {return false}
  if (next && (!parsePlugin(JSON.stringify(next.plugin)) ||
    (next.workspace !== undefined && !text(next.workspace,512)) ||
    items.some(({plugin}) => plugin.id === next.plugin.id && plugin.id !== previous))) {return false}
  const plugins = items.flatMap((entry) => entry.plugin.id === previous ? next ? [next] : [] : [entry])
  if (!previous && next) {plugins.push(next)}
  if (plugins.length > maxPlugins) {return false}
  localStorage.setItem(storage, JSON.stringify(plugins))
  usePlugins.setState({plugins})
  return true
}

export const activePlugins = (workspace?: string) => usePlugins.getState().plugins
  .filter((entry) => entry.enabled && (!entry.workspace || entry.workspace === workspace))
  .map(({plugin,workspace}) => ({...plugin,workspace}))
