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
  subSessions: number
  skippedTools: number
}

const snapshotId = async (snapshot: unknown) => {
  const bytes = new TextEncoder().encode(JSON.stringify(snapshot))
  const hash = new Uint8Array(await crypto.subtle.digest('SHA-256', bytes))
  return 'dsh-' + Array.from(hash, (byte) => byte.toString(16).padStart(2, '0')).join('')
}

export const readDshArchive = async (file: File): Promise<DshImport> => {
  if (file.size > 256 * mib) {
    return fail('dshImportTooLarge')
  }
  if (!(await isZipFile(file))) {
    return fail('dshImportInvalid')
  }
  try {
    const entries = new Map<string, ArchiveEntry>()
    let uncompressed = 0
    for await (const entry of readArchive(file)) {
      uncompressed += entry.size
      if (uncompressed > 384 * mib) {
        return fail('dshImportTooLarge')
      }
      entries.set(entry.path, entry)
    }
    if ([...entries.keys()].filter((path) => sessionLogName.test(path)).length !== 1) {
      return fail('dshImportInvalid')
    }
    const root = entries.get('session.v4.jsonl')
    if (!root) {
      return fail('dshImportVersion')
    }
    if (root.size > 32 * mib) {
      return fail('dshImportTooLarge')
    }
    const log = await readEntry(root)
    let jsonl: string
    try {
      jsonl = new TextDecoder('utf-8', { fatal: true }).decode(await log.arrayBuffer())
    } catch {
      return fail('dshImportInvalid')
    }
    const { sourceId, session, attachmentPaths, skippedTools } = readDshLog(jsonl)
    const id = await snapshotId([sourceId, session, [...attachmentPaths]])
    const files: StoredFile[] = []
    const imagePaths = new Map(
      [...attachmentPaths].flatMap(([key, attachment]) =>
        attachment.isImage ? [[attachment.path, { key, attachment }] as const] : []
      )
    )
    const images = new Map<string, Blob>()
    let imageBytes = 0
    let subSessions = 0
    for (const entry of entries.values()) {
      if (entry === root) {
        continue
      }
      if (
        entry.path.startsWith('subagents/') &&
        sessionLogName.test(entry.path.split('/').at(-1) ?? '')
      ) {
        subSessions++
      }
      const image = imagePaths.get(entry.path)
      if (!image || entry.size > 16 * mib || imageBytes + entry.size > 96 * mib) {
        await skipEntry(entry)
        continue
      }
      const blob = await readEntry(entry, imageType)
      if (blob.type === image.attachment.mimeType) {
        imageBytes += blob.size
        images.set(image.key, blob)
        files.push({ id: id + '-' + image.key, blob })
      }
    }
    let missingAttachments = 0
    let metadataOnly = 0
    for (const [key, attachment] of attachmentPaths) {
      if (attachment.isImage ? !images.has(key) : !entries.has(attachment.path)) {
        missingAttachments++
      } else if (!attachment.isImage) {
        metadataOnly++
      }
    }
    for (const message of session.messages) {
      if (message.role === 'user') {
        message.files = message.files.map((attachment) => {
          const image = images.get(attachment.id)
          return {
            ...attachment,
            id: id + '-' + attachment.id,
            size: image?.size ?? attachment.size,
            mimeType: image?.type ?? '',
          }
        })
      }
    }
    return {
      session: { ...session, id },
      files,
      missingAttachments,
      metadataOnly,
      subSessions,
      skippedTools,
    }
  } catch (error) {
    throw error instanceof ArchiveError ? new BackupError('dshImportInvalid') : error
  }
}
