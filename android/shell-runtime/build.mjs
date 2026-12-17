import { copyFile, cp, readFile, writeFile } from 'node:fs/promises'
import { build } from 'esbuild'
import guestBuffer from './guest-buffer.mjs'
import { dirname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const root = dirname(fileURLToPath(import.meta.url))
await build({
  absWorkingDir: root,
  entryPoints: ['worker.mjs'],
  bundle: true,
  inject: [resolve(root, 'buffer.mjs')],
  platform: 'browser',
  minify: true,
  target: 'chrome110',
  outfile: resolve(root, '../../android/app/build/generated/shellRuntime/shell/worker.js'),
  plugins: [{
    name: 'disable-node-compression',
    setup(builder) {
      builder.onLoad({ filter: /[\\/]guest-buffer\.mjs$/ }, () => ({ contents: guestBuffer, loader: 'text' }))
      builder.onResolve({ filter: /^node:zlib$/ }, () => ({ path: 'zlib', namespace: 'disabled' }))
      builder.onLoad({ filter: /.*/, namespace: 'disabled' }, () => ({
        contents: "export const constants={}, gzipSync=()=>{throw Error('unavailable')}, gunzipSync=gzipSync",
      }))
    },
  }],
})
await copyFile(resolve(root, 'node_modules/just-bash/LICENSE'),
  resolve(root, '../../android/app/build/generated/shellRuntime/shell/LICENSE'))
for (const file of ['isomorphic-git/LICENSE.md', 'async-lock/LICENSE', 'crc-32/LICENSE', 'ignore/LICENSE-MIT',
  'diff/LICENSE', 'pako/LICENSE', 'pify/license', 'buffer/LICENSE', 'base64-js/LICENSE', 'ieee754/LICENSE']) {
  await copyFile(resolve(root, 'node_modules', file),
    resolve(root, '../../android/app/build/generated/shellRuntime/shell/LICENSE-' + file.split('/')[0]))
}

// diff3 distributes the two notices in its source headers only.
const notices = await Promise.all(['diff3.js', 'onp.js'].map(async name => {
  const source = await readFile(resolve(root, 'node_modules/diff3', name), 'utf8')
  const header = source.match(/^(?:\/\/[^\n]*\n)+|^\/\*[\s\S]*?\*\//)?.[0]
  if (!header?.includes('Copyright')) throw Error('Missing diff3 license header')
  return header
}))
await writeFile(resolve(root, '../../android/app/build/generated/shellRuntime/shell/LICENSE-diff3'), notices.join('\n'))

const output = resolve(root, '../app/build/generated/shellRuntime/shell')
const python = resolve(root, 'node_modules/@webpodjs/tool-cpython')
await copyFile(resolve(python, 'bin/python.wasm'), resolve(output, 'python.wasm'))
await copyFile(resolve(python, 'lib/python315.zip'), resolve(output, 'python315.zip'))
await cp(resolve(python, 'licenses'), resolve(output, 'python-licenses'), { recursive: true })
for (const [pkg, name] of [
  ['@bjorn3/browser_wasi_shim/LICENSE-MIT', 'wasi'],
  ['quickjs-emscripten-core/LICENSE', 'quickjs-core'],
  ['@jitl/quickjs-singlefile-browser-release-sync/LICENSE', 'quickjs'],
]) await copyFile(resolve(root, 'node_modules', pkg), resolve(output, 'LICENSE-' + name))
