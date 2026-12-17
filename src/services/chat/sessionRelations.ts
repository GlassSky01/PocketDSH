import type { SessionSummary } from './types.js'

export type SessionLinks = { parent?: SessionSummary; children: SessionSummary[] }

/** Index only edges that resolve to a root in the same workspace. Ignore broken
 * links from separately deleted sessions and cyclic data from legacy backups. */
export const indexSessionLinks = (sessions: SessionSummary[]) => {
  const byId = new Map(sessions.map((session) => [session.id, session]))
  const roots = new Map<string, boolean>()
  const links = new Map<string, SessionLinks>()
  const get = (id: string) => {
    const entry: SessionLinks = links.get(id) ?? { children: [] }
    links.set(id, entry)
    return entry
  }
  for (const session of sessions) {
    if (!session.relation) {continue}
    const seen = new Set<string>()
    let current: SessionSummary | undefined = session
    while (current?.relation && !roots.has(current.id) && !seen.has(current.id)) {
      seen.add(current.id)
      const parent = byId.get(current.relation.parentId)
      current = parent?.workspaceId === session.workspaceId ? parent : undefined
    }
    const valid = !!current && (!current.relation || roots.get(current.id) === true)
    for (const id of seen) {roots.set(id, valid)}
    if (!valid) {continue}
    const parent = byId.get(session.relation.parentId)
    if (parent) {
      get(session.id).parent = parent
      get(parent.id).children.push(session)
    }
  }
  return links
}
