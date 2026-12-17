import { build } from 'esbuild'
import { dirname } from 'node:path'
import { fileURLToPath } from 'node:url'

// Bundle the same Buffer implementation as the worker for execution *inside*
// QuickJS. Only source code crosses the VM boundary, never host functions.
const { outputFiles } = await build({
  stdin: {
    contents: "globalThis.Buffer = require('buffer').Buffer",
    resolveDir: dirname(fileURLToPath(import.meta.url)),
  },
  bundle: true,
  write: false,
  platform: 'browser',
  format: 'iife',
  minify: true,
})
export default outputFiles[0].text
