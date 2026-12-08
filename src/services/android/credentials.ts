import { callAndroid, isAndroidApp } from './bridge.js'

const bootstrap = window as Window & { __pocketDshKeys?: Record<string, string> }
const keys = new Map(Object.entries(bootstrap.__pocketDshKeys ?? {}))
delete bootstrap.__pocketDshKeys

export const readAndroidKey = (id: string) => keys.get(id)

export const saveAndroidKey = async (id: string, value: string | null) => {
  if (isAndroidApp) {
    await callAndroid('vault.set', { id, value })
    if (value) {
      keys.set(id, value)
    } else {
      keys.delete(id)
    }
  }
}
