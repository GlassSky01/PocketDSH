import { runWorkflow } from './workflow.mjs'
import { runPlugin } from './plugin.mjs'
import { fileBroker } from './broker.mjs'
import { runScript } from './runtime.mjs'

const { request, reply } = fileBroker(data => self.postMessage(data))

self.onmessage = async ({ data }) => {
  if (data.id) {
    reply(data)
    return
  }
  try {
    if (data.workflow) {
      self.postMessage(await runWorkflow(data.workflow, request))
      return
    }
    if (data.plugin) {
      self.postMessage(await runPlugin(data.plugin))
      return
    }
    const result = await runScript(request, data)
    if (JSON.stringify({ ...result, git: undefined, changes: undefined }).length > 2097152) throw Error('Output exceeds 2 MiB')
    // The byte budget is enforced before serialization and again on Android.
    // Leave room for Base64 and path metadata on the wire.
    if (JSON.stringify(result.changes).length > 6291456) throw Error('Script changes too large')
    self.postMessage(result)
  } catch (error) {
    self.postMessage({ error: String(error).slice(0, 500) })
  }
}
