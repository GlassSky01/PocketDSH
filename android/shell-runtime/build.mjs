import { copyFile } from 'node:fs/promises'
import { build } from 'esbuild'
import { dirname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const root = dirname(fileURLToPath(import.meta.url))
await build({
  absWorkingDir: root,
  entryPoints: ['worker.mjs'],
  bundle: true,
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
