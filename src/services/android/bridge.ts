type AndroidChannel = {
  postMessage: (message: string) => void
  onmessage: ((event: MessageEvent<string>) => void) | null
}

const channel = (window as Window & { PocketDSHNative?: AndroidChannel }).PocketDSHNative
export const isAndroidApp = Boolean(channel)

type PendingCall = {
  resolve: (value: unknown) => void
  reject: (error: Error) => void
  timer?: number
}

const pending = new Map<string, PendingCall>()

if (channel) {
  channel.onmessage = ({ data }) => {
    const { callId, value, error } = JSON.parse(data) as {
      callId: string
      value?: unknown
      error?: string
    }
    const call = pending.get(callId)
    if (call) {
      pending.delete(callId)
      window.clearTimeout(call.timer)
      if (error) {
        call.reject(new Error(error))
      } else {
        call.resolve(value)
      }
    }
  }
}

export const callAndroid = <T>(
  method: string,
  args: Record<string, unknown>,
  timeoutMs: number | null = 30_000
): Promise<T> =>
  new Promise((resolve, reject) => {
    if (!channel) {
      reject(new Error('The Android app bridge is unavailable.'))
      return
    }
    const callId = crypto.randomUUID()
    const timer = timeoutMs === null ? undefined : window.setTimeout(() => {
      pending.delete(callId)
      reject(new Error('The Android app did not respond.'))
    }, timeoutMs)
    pending.set(callId, { resolve: (value) => resolve(value as T), reject, timer })
    try {
      channel.postMessage(JSON.stringify({ callId, method, args }))
    } catch (error) {
      pending.delete(callId)
      window.clearTimeout(timer)
      reject(error)
    }
  })
