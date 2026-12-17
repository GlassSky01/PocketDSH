import { create } from 'zustand'
import { useAgentSettings } from '../agentSettings.js'
import { callAndroid, isAndroidApp } from './bridge.js'

export type Job = {
  id: string
  session: string
  reply: string
  label: string
  status: 'running' | 'stopping' | 'completed' | 'failed' | 'killed'
  startedAt: number
  finishedAt?: number
  detail: string
  revision: number
  pending: boolean
}

export const useJobs = create<{ rows: Job[] }>(() => ({ rows: [] }))
let watching = false

export function watchJobs(wake: (job: Job) => Promise<void>) {
  if (!isAndroidApp || watching) {return}
  watching = true
  let timer: number | undefined
  let busy = false
  async function refresh() {
    if (busy || !useAgentSettings.getState().shell) {return}
    busy = true
    try {
      const rows = await callAndroid<Job[]>('jobs.list', {})
      const settings = useAgentSettings.getState()
      if (!settings.shell) {return}
      if (rows.length || useJobs.getState().rows.length) {useJobs.setState({ rows })}
      if (settings.jobWake) {
        for (const row of rows) {
          if (row.pending) {await wake(row)}
        }
      }
    } catch {
      // The bridge may be reconnecting. Keep the previous snapshot until the next poll.
    } finally {
      busy = false
    }
  }
  function configure() {
    window.clearInterval(timer)
    if (!useAgentSettings.getState().shell) {
      useJobs.setState({ rows: [] })
      return
    }
    void refresh()
    timer = window.setInterval(refresh, 1000)
  }
  configure()
  useAgentSettings.subscribe((next, previous) => {
    if (next.shell !== previous.shell || next.jobWake !== previous.jobWake) {configure()}
  })
  document.addEventListener('pocketdshjobs', () => {void refresh()})
  document.addEventListener('visibilitychange', () => {if (!document.hidden) {void refresh()}})
}
