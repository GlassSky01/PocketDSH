import type { StoredFile } from '../db.js'
import type { Session } from '../types.js'
import { readDshLog } from './dshLog.js'
import { BackupError, fail } from './errors.js'
import { imageType } from './imageType.js'
import {
  ArchiveError,
  isZipFile,
  readArchive,
  readEntry,
  skipEntry,
  type ArchiveEntry,
} from './zipReader.js'

const mib = 1024 * 1024
const sessionLogName = /^session(?:\.v\d+)?\.jsonl$/

export type DshImport = {
  session: Session
  files: StoredFile[]
  missingAttachments: number
  metadataOnly: number
  children: Session[]
  skippedChildren: number
  skippedTools: number
}

const snapshotId = async (snapshot: unknown) => {
  const bytes = new TextEncoder().encode(JSON.stringify(snapshot))
  const hash = new Uint8Array(await crypto.subtle.digest('SHA-256', bytes))
  return 'dsh-' + Array.from(hash, (byte) => byte.toString(16).padStart(2, '0')).join('')
}

type ParsedLog = ReturnType<typeof readDshLog>

const parseLog = async (entry: ArchiveEntry): Promise<ParsedLog> => {
  if (entry.size > 32 * mib) {return fail('dshImportTooLarge')}
  const data = await (await readEntry(entry)).arrayBuffer()
  let text: string
  try {
    text = new TextDecoder('utf-8', { fatal: true }).decode(data)
  } catch {
    return fail('dshImportInvalid')
  }
  return readDshLog(text)
}

// Desktop DSH exports descendants in a flat directory, even for nested agents.
// Only the header establishes an edge, and edges never leave this import.
const readTree = async (entries: Map<string, ArchiveEntry>, root: ArchiveEntry) => {
  const main = await parseLog(root)
  const id = await snapshotId([main.sourceId, main.session, [...main.attachmentPaths]])
  const logs = new Map<string, ParsedLog>([[main.sourceId, main]])
  const childrenByParent = new Map<string, ParsedLog[]>()
  let logBytes = root.size
  let count = 0
  for (const entry of entries.values()) {
    const parts = entry.path.split('/')
    if (parts[0] !== 'subagents' || !sessionLogName.test(parts.at(-1) ?? '')) {continue}
    logBytes += entry.size
    if (++count > 256 || logBytes > 64 * mib || entry.size > 32 * mib) {return fail('dshImportTooLarge')}
    if (parts.length !== 3 || parts[2] !== 'session.v4.jsonl') {
      await skipEntry(entry)
      continue
    }
    let child: ParsedLog
    try {
      child = await parseLog(entry)
    } catch (error) {
      if (error instanceof BackupError && error.key !== 'dshImportTooLarge') {continue}
      throw error
    }
    if (!child.parentSource || child.sourceId.replace(/[^A-Za-z0-9_-]/g, '_') !== parts[1] ||
      logs.has(child.sourceId)) {continue}
    logs.set(child.sourceId, child)
    const children = childrenByParent.get(child.parentSource) ?? []
    children.push(child)
    childrenByParent.set(child.parentSource, children)
  }
  const tree: { log: ParsedLog; session: Session }[] = [{ log: main, session: { ...main.session, id } }]
  for (const node of tree) {
    for (const child of childrenByParent.get(node.log.sourceId) ?? []) {
      tree.push({
        log: child,
        session: {
          ...child.session,
          id: id + '-child-' + tree.length,
          relation: { parentId: node.session.id, kind: 'subagent', ...(child.label ? { label: child.label } : {}) },
        },
      })
    }
  }
  return { tree, skippedChildren: count - tree.length + 1 }
}

export const readDshArchive = async (file: File): Promise<DshImport> => {
  if (file.size > 256 * mib) {return fail('dshImportTooLarge')}
  if (!(await isZipFile(file))) {return fail('dshImportInvalid')}
  try {
    const entries = new Map<string, ArchiveEntry>()
    let uncompressed = 0
    for await (const entry of readArchive(file)) {
      uncompressed += entry.size
      if (uncompressed > 384 * mib) {return fail('dshImportTooLarge')}
      if (entries.has(entry.path)) {return fail('dshImportInvalid')}
      entries.set(entry.path, entry)
    }
    if ([...entries.keys()].filter((path) => sessionLogName.test(path)).length !== 1) {
      return fail('dshImportInvalid')
    }
    const root = entries.get('session.v4.jsonl')
    if (!root) {return fail('dshImportVersion')}
    const { tree, skippedChildren } = await readTree(entries, root)
    const session = tree[0].session
    const files: StoredFile[] = []
    let imageBytes = 0
    let missingAttachments = 0
    let metadataOnly = 0
    let skippedTools = 0
    const attachments = new Map<string, { id: string; image?: Blob }>()
    for (const node of tree) {
      skippedTools += node.log.skippedTools
      const local = new Map<string, { id: string; image?: Blob }>()
      for (const [key, ref] of node.log.attachmentPaths) {
        // A fork may reuse an image already referenced in the root log.
        let stored = attachments.get(ref.path)
        if (!stored) {
          const entry = entries.get(ref.path)
          stored = { id: session.id + '-attachment-' + attachments.size }
          if (ref.isImage && entry && entry.size <= 16 * mib && imageBytes + entry.size <= 96 * mib) {
            const blob = await readEntry(entry, imageType)
            imageBytes += blob.size
            if (blob.type === ref.mimeType) {
              stored.image = blob
              files.push({ id: stored.id, blob })
            }
          } else if (entry) {
            await skipEntry(entry)
          }
          if (ref.isImage ? !stored.image : !entry) {missingAttachments++}
          else if (!ref.isImage) {metadataOnly++}
          attachments.set(ref.path, stored)
        }
        local.set(key, stored)
      }
      for (const message of node.session.messages) {
        if (message.role !== 'user') {continue}
        message.files = message.files.map((attachment) => {
          const stored = local.get(attachment.id)
          if (!stored) {return fail('dshImportInvalid')}
          return { ...attachment, id: stored.id, size: stored.image?.size ?? attachment.size,
            mimeType: stored.image?.type ?? '' }
        })
      }
    }
    for (const entry of entries.values()) {
      if (entry !== root && !attachments.has(entry.path) &&
        !(entry.path.startsWith('subagents/') && sessionLogName.test(entry.path.split('/').at(-1) ?? ''))) {
        await skipEntry(entry)
      }
    }
    return { session, children: tree.slice(1).map((node) => node.session), files, missingAttachments,
      metadataOnly, skippedChildren, skippedTools }
  } catch (error) {
    throw error instanceof ArchiveError ? new BackupError('dshImportInvalid') : error
  }
}

/** Allocate one identity namespace per import, including repeated imports of the same ZIP. */
export const instantiateDshImport = (data: DshImport, workspaceId: string, nonce: string) => {
  const snapshotId = data.session.id
  const id = snapshotId + '-' + nonce
  const copyId = (original: string) => id + original.slice(snapshotId.length)
  const sessions = [data.session, ...data.children].map((session): Session => ({
    ...session, id: copyId(session.id), workspaceId,
    ...(session.relation ? { relation: { ...session.relation, parentId: copyId(session.relation.parentId) } } : {}),
    messages: session.messages.map((message) => message.role === 'user'
      ? { ...message, files: message.files.map((file) => ({ ...file, id: copyId(file.id) })) }
      : message),
  }))
  return { id, sessions, files: data.files.map((file) => ({ ...file, id: copyId(file.id) })) }
}
