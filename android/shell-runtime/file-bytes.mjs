import { Buffer } from 'buffer'

const decoder = new TextDecoder('utf-8', { fatal: true, ignoreBOM: true })
const encoder = new TextEncoder()
export const fileLimit = 2097152
export const outputLimit = 4194304

// Text stays readable over the bridge. All other data uses a tagged value so
// that any string, including a literal Base64 string or a BOM, round-trips.
export function encodeFile(bytes) {
  if (bytes.length > fileLimit) throw Error('File exceeds 2 MiB')
  if (!bytes.includes(0)) {
    try { return decoder.decode(bytes) } catch { /* not UTF-8 */ }
  }
  return { bytes: Buffer.from(bytes).toString('base64') }
}

export function decodeFile(value) {
  if (typeof value === 'string') {
    const data = encoder.encode(value)
    if (data.length > fileLimit) throw Error('File exceeds 2 MiB')
    return data
  }
  if (typeof value?.bytes !== 'string' || value.bytes.length > Math.ceil(fileLimit / 3) * 4) {
    throw Error('Invalid binary file data')
  }
  const bytes = Buffer.from(value.bytes, 'base64')
  if (bytes.length > fileLimit || bytes.toString('base64') !== value.bytes) throw Error('Invalid binary file data')
  return Uint8Array.from(bytes)
}

export function sameBytes(left, right) {
  if (left === right) return true
  if (!left || !right || left.length !== right.length) return false
  for (let i = 0; i < left.length; i++) if (left[i] !== right[i]) return false
  return true
}
