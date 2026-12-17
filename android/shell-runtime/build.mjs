import { copyFile } from 'node:fs/promises'
import { build } from 'esbuild'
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
