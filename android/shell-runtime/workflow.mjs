import { isolatedContext } from './plugin.mjs'

// This whole function is compiled in QuickJS. The returned function handle stays
// with the host. No host function, object, timer or VM handle enters the script.
function workflowGuest(serialized) {
  'use strict'
  const { script, args } = JSON.parse(serialized)
  const pending = new Map()
  let sequence = 0
  let phaseName
  let events = 0
  let result
  let done = false
  let failure
  const starts = []
  const logs = []

  function invalid(message) {
    failure ||= message
    throw Error(message)
  }
  function record(message) {
    if (++events > 256 || message.length > 2048) invalid('Workflow log exceeds its limit')
    logs.push(message)
  }
  function phase(title) {
    if (typeof title !== 'string' || !title.trim() || title.length > 256) invalid('Expected a phase title')
    phaseName = title
    record('[' + title + ']')
  }
  function log(message) {
    if (typeof message !== 'string') invalid('log() requires text')
    record(message)
  }
  function agent(prompt, opts = {}) {
    if (typeof prompt !== 'string' || !prompt.trim() || prompt.length > 65536) invalid('Invalid agent prompt')
    if (!opts || typeof opts !== 'object' || Array.isArray(opts)) invalid('Invalid agent options')
    if (++sequence > 64) invalid('Workflow agent cap exceeded')
    for (const key of Object.keys(opts)) {
      if (key === 'schema') {
        if (opts.schema?.type !== 'object') invalid('Expected an object schema')
      } else if (!['label', 'phase', 'provider', 'model'].includes(key) ||
        typeof opts[key] !== 'string' || !opts[key].trim() || opts[key].length > 256) {
        invalid('Unknown or invalid agent option: ' + key)
      }
    }
    const id = sequence
    const copy = JSON.parse(JSON.stringify(opts))
    if (phaseName && !copy.phase) copy.phase = phaseName
    starts.push({ id, prompt, opts: copy })
    return new Promise(resolve => pending.set(id, resolve))
  }
  function items(input) {
    if (!Array.isArray(input) || input.length > 1024) invalid('Expected an array with at most 1024 items')
  }
  function parallel(thunks) {
    items(thunks)
    if (!thunks.every(fn => typeof fn === 'function')) invalid('Expected functions in parallel()')
    return Promise.all(thunks.map(async fn => {
      try { return await fn() } catch { return null }
    }))
  }
  function pipeline(input, ...stages) {
    items(input)
    if (!stages.length || !stages.every(fn => typeof fn === 'function')) invalid('Expected stage functions in pipeline()')
    return Promise.all(input.map(async (item, index) => {
      let value = item
      try {
        for (const stage of stages) value = await stage(value, item, index)
        return value
      } catch { return null }
    }))
  }

  const AsyncFunction = Object.getPrototypeOf(async function () {}).constructor
  const program = new AsyncFunction('agent', 'parallel', 'pipeline', 'phase', 'log', 'args', '"use strict";\n' + script)
  program(agent, parallel, pipeline, phase, log, args).then(value => {
    if (value === undefined) failure ||= 'Workflow must return a JSON value'
    done = true
    result = value
  }, error => { failure ||= String(error).slice(0, 512) || 'Workflow failed' })

  return function exchange(response) {
    if (response !== undefined) {
      for (const { id, value } of JSON.parse(response)) {
        const resolve = pending.get(id)
        if (!resolve) invalid('Unexpected agent result')
        pending.delete(id)
        resolve(value)
      }
      return
    }
    if (failure) throw Error(failure)
    if (done && pending.size) throw Error('Await every agent before returning')
    return JSON.stringify({ starts: starts.splice(0), logs: logs.splice(0), pending: pending.size, done, result })
  }
}

// Bound cross-realm data before it reaches Android's recursive JSON decoder.
function packet(raw) {
  if (!raw || raw.length > 524288) throw Error('Workflow message exceeds its limit')
  const value = JSON.parse(raw)
  const stack = [[value, 0]]
  let remaining = 65536
  while (stack.length) {
    const [node, depth] = stack.pop()
    if (depth > 40 || --remaining < 0) throw Error('Workflow value is too complex')
    if (node && typeof node === 'object') {
      for (const item of Object.values(node)) stack.push([item, depth + 1])
    }
  }
  return value
}

export async function runWorkflow(payload, request) {
  const input = JSON.stringify(payload)
  if (input.length > 262144 || typeof payload.script !== 'string' || payload.script.length > 65536) {
    throw Error('Invalid or oversized workflow')
  }
  const { vm, inject, resetDeadline } = await isolatedContext(32 * 1024 * 1024, 2000)
  let exchange
  let jobs = 0
  let cpuMs = 0
  const unwrap = response => {
    if (!response.error) return response.value
    try {
      const error = vm.dump(response.error)
      throw Error(String(error?.message || 'Workflow failed').slice(0, 512))
    } finally { response.error.dispose() }
  }
  try {
    inject('input', input)
    let start = Date.now()
    exchange = unwrap(vm.evalCode('(' + workflowGuest.toString() + ')(input)', 'workflow.js'))
    for (let batch = 0; batch < 66; batch++) {
      while (vm.runtime.hasPendingJob()) {
        jobs += unwrap(vm.runtime.executePendingJobs(128))
        if (jobs > 32768) throw Error('Workflow promise limit exceeded')
      }
      const value = unwrap(vm.callFunction(exchange, vm.undefined))
      let message
      try { message = packet(vm.getString(value)) } finally { value.dispose() }
      cpuMs += Date.now() - start
      if (cpuMs > 8000) throw Error('Workflow script CPU limit exceeded')
      const { starts, logs, done, pending, result } = message
      if (!Array.isArray(starts) || !Array.isArray(logs)) throw Error('Invalid workflow message')
      if (!done && !pending) throw Error('Workflow promise cannot make progress')
      if (done && (!Object.hasOwn(message, 'result') || JSON.stringify(result).length > 65536)) {
        throw Error('Invalid or oversized workflow result')
      }
      if (!done || logs.length) {
        const replies = await request('workflow', JSON.stringify({ starts, logs, done }))
        if (!done) {
          if (!Array.isArray(replies) || !replies.length) throw Error('No agent reply')
          resetDeadline()
          start = Date.now()
          const response = vm.newString(JSON.stringify(replies))
          try { unwrap(vm.callFunction(exchange, vm.undefined, response)).dispose() }
          finally { response.dispose() }
        }
      }
      if (done) return { result }
    }
    throw Error('Workflow batch limit exceeded')
  } finally {
    exchange?.dispose()
    // QuickJS cannot free a runtime with live promise jobs. After a job cap
    // violation, discard the whole private WASM instance with this Worker
    // instead of executing more script just to empty its queue.
    if (!vm.runtime.hasPendingJob()) vm.dispose()
  }
}
