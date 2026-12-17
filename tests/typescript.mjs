import { readFileSync } from 'node:fs'
import { registerHooks, stripTypeScriptTypes } from 'node:module'

/** Keep package resolution intact. Only source imports use .js for .ts files. */
export const typescript = (stubs = {}) => registerHooks({
  resolve(name, context, next) {
    if (Object.hasOwn(stubs, name)) {
      return { url: 'data:text/javascript,' + encodeURIComponent(stubs[name]), shortCircuit: true }
    }
    return next(name.startsWith('.') && context.parentURL?.endsWith('.ts') ? name.replace(/\.js$/, '.ts') : name, context)
  },
  load(url, context, next) {
    if (!url.endsWith('.ts')) {return next(url, context)}
    return { format: 'module', source: stripTypeScriptTypes(readFileSync(new URL(url), 'utf8'), { mode: 'transform' }),
      shortCircuit: true }
  },
})
