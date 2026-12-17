import variant from '@jitl/quickjs-singlefile-browser-release-sync'
import { newQuickJSWASMModuleFromVariant } from 'quickjs-emscripten-core'

// No shell, filesystem, Android bridge or window enters the guest. Each call
// owns a fresh context. Only a successful JSON result can commit private state.
export async function isolatedContext(memory, budgetMs) {
  const runtime = await newQuickJSWASMModuleFromVariant(variant)
  const vm = runtime.newContext()
  vm.runtime.setMemoryLimit(memory)
  vm.runtime.setMaxStackSize(512 * 1024)
  let deadline = Date.now() + budgetMs
  vm.runtime.setInterruptHandler(() => Date.now() > deadline)
  function resetDeadline() { deadline = Date.now() + budgetMs }
  function inject(name, text) {
    const handle = vm.newString(text)
    try { vm.setProp(vm.global, name, handle) } finally { handle.dispose() }
  }
  function evaluate(code) {
    const result = vm.evalCode(code, 'extension.js')
    if (result.error) {
      try {
        const error = vm.dump(result.error)
        throw Error(String(error?.message || 'Extension failed').slice(0, 512))
      } finally { result.error.dispose() }
    }
    try { return vm.typeof(result.value) === 'string' ? vm.getString(result.value) : undefined }
    finally { result.value.dispose() }
  }
  return { vm, evaluate, inject, resetDeadline }
}

function pluginMain(serialized) {
  'use strict'
  const { body, args, state, context } = JSON.parse(serialized)
  const fn = new Function('args', 'state', 'context', '"use strict";\n' + body)
  const value = fn(args, state, Object.freeze(context))
  if (value && typeof value.then === 'function') throw Error('A local tool must return a synchronous value')
  if (value === undefined) throw Error('Expected a JSON value or text')
  return JSON.stringify({ output: typeof value === 'string' ? value : JSON.stringify(value), state })
}

export async function runPlugin(payload) {
  const input = JSON.stringify(payload)
  if (input.length > 262144 || typeof payload.body !== 'string' || payload.body.length > 16384) {
    throw Error('Plugin input exceeds its limit')
  }
  const { vm, evaluate, inject } = await isolatedContext(16 * 1024 * 1024, 1500)
  try {
    inject('input', input)
    const raw = evaluate('(' + pluginMain.toString() + ')(input)')
    if (!raw || raw.length > 131072) throw Error('Invalid or oversized plugin output')
    const result = JSON.parse(raw)
    if (typeof result.output !== 'string' || !result.state || Array.isArray(result.state) ||
      typeof result.state !== 'object' || JSON.stringify(result.state).length > 8192) {
      throw Error('Expected text and at most 8 KiB of plugin state')
    }
    return result
  } finally { vm.dispose() }
}
