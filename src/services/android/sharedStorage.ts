import { callAndroid } from './bridge.js'

export type SharedStorageStatus = { supported: boolean; granted: boolean; homeLinked: boolean }

export const getSharedStorageStatus = () =>
  callAndroid<SharedStorageStatus>('sharedStorage.status', {}, 1500)

export const openSharedStorageSettings = () =>
  callAndroid<SharedStorageStatus>('sharedStorage.openSettings', {}, null)
