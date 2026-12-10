const extensions = new Map([
  ['image/png', 'png'],
  ['image/jpeg', 'jpg'],
  ['image/webp', 'webp'],
  ['image/gif', 'gif'],
])

const unsafePathCharacter = (character: string) =>
  character === '/' ||
  character === '\\' ||
  character.charCodeAt(0) < 32 ||
  character.charCodeAt(0) === 127

type DshAttachment = {
  path: string
  name: string
  size: number
  isImage: boolean
  mimeType: string
}

export const readDshAttachment = (block: Record<string, unknown>): DshAttachment | null => {
  if (block.type !== 'image' && block.type !== 'file') {
    return null
  }
  if (
    !block.attachment ||
    typeof block.attachment !== 'object' ||
    Array.isArray(block.attachment)
  ) {
    return null
  }
  const {
    attachmentId: id,
    mediaType,
    bytes,
    name: originalName,
  } = block.attachment as Record<string, unknown>
  const size = typeof bytes === 'number' && Number.isSafeInteger(bytes) && bytes >= 0 ? bytes : 0
  const name = typeof originalName === 'string' ? originalName : ''
  if (typeof id !== 'string' || !id || id.length > 256) {
    return null
  }
  if (block.type === 'image') {
    const mimeType = typeof mediaType === 'string' ? mediaType : ''
    const extension = extensions.get(mimeType)
    if (!extension || id === '.' || id === '..' || Array.from(id).some(unsafePathCharacter)) {
      return null
    }
    const basename = id + '.' + extension
    return {
      path: ('media/' + basename).normalize('NFC'),
      name: name || basename,
      size,
      isImage: true,
      mimeType,
    }
  }
  const digest = id.replace(/^sha256:/, '')
  if (!/^[0-9a-f]{64}$/.test(digest)) {
    return null
  }
  const sanitized = Array.from(name, (character) =>
    unsafePathCharacter(character) ? '_' : character
  ).join('')
  const basename = !sanitized || sanitized === '.' || sanitized === '..' ? 'file' : sanitized
  const path = ['files', digest.slice(0, 2), digest, basename].join('/').normalize('NFC')
  return { path, name: name || basename, size, isImage: false, mimeType: '' }
}
