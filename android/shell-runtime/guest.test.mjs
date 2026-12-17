import test from 'node:test'
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { workspace } from './workspace.mjs'
import { pythonCommands } from './guest-python.mjs'

function fixture(files = {}) {
  const request = async (op, key) => {
    const path = key.slice('/work/'.length)
    if (op === 'list') {
      const prefix = path ? path + '/' : ''
      return [...new Set(Object.keys(files).filter(p => p.startsWith(prefix)).map(p =>
        p.slice(prefix.length).replace(/\/.*$/, '/')))]
    }
    if (op === 'read' || op === 'readOptional') return files[path] ?? null
    if (op === 'directory') return null
    throw Error(op)
  }
  return workspace(request)
}

const assets = name => readFile(new URL('./node_modules/@webpodjs/tool-cpython/' +
  (name.endsWith('.wasm') ? 'bin/' : 'lib/') + name, import.meta.url))
const context = { cwd: '/work', env: new Map([['WHO', '本地']]), stdin: Buffer.from('一\n二\n').toString('latin1') }

test('offline CPython loads local modules, accepts stdin, scripts and modules and persists UTF-8 text', async () => {
  const drive = fixture({ 'data.txt': '中文', 'main.py': 'from helper import greet\nimport sys\nprint(greet(sys.argv[1]))',
    'helper.py': 'import os\ndef greet(name):\n    return os.environ["WHO"] + name\n', 'binary': false })
  const [python] = pythonCommands(drive, assets)
  const run = async argv => {
    const result = await python.execute(argv, context)
    assert.equal(result.exitCode, 0, result.stderr)
    assert.equal(result.stderr, '')
    return result.stdout
  }
  assert.equal(await run(['main.py', '脚本']), '本地脚本\n')
  assert.equal(await run(['-c', 'import sys,os;print(os.getcwd());print(sys.stdin.read(),end="")']), '/work\n一\n二\n')
  assert.equal(await run(['-c', 'from pathlib import Path; Path("new.txt").write_text(Path("data.txt").read_text()+"!")']), '')
  assert.equal(await run(['-c', 'import json; print(json.dumps([open("/work/new.txt").read()],ensure_ascii=False))']), '["中文!"]\n')
  assert.deepEqual(await drive.changes(), [{ path: '/work/new.txt', text: '中文!' }])
})

test('Python cannot publish failed changes, read device paths or replace skipped files', async () => {
  for (const code of ['open("new","w").write("bad"); raise Exception("stop")', 'open("/data/private")',
    'import socket;socket.socket()', 'import subprocess;subprocess.run(["sh"])', 'open("ignored","w").write("changed")']) {
    const drive = fixture({ ignored: false })
    const [python] = pythonCommands(drive, assets)
    const result = await python.execute(['-c', code], context)
    assert.notEqual(result.exitCode, 0, code)
    assert.deepEqual(await drive.changes(), [])
  }
})

import { javascriptCommands } from './guest-js.mjs'

test('QuickJS supports local CommonJS, JSON, text files and process arguments with no host APIs', async () => {
  const drive = fixture({ 'data/value.json': '{"x":"文字"}', 'lib/cat.js': 'module.exports = t => t + require("../data/value.json").x',
    'index.js': 'const fs=require("node:fs"); console.log(require("./lib/cat")(process.argv[2])); fs.writeFileSync("out",fs.readFileSync(0))' })
  const [command] = javascriptCommands(drive)
  const result = await command.execute(['index.js', '参数'], context)
  assert.equal(result.exitCode, 0, result.stderr)
  assert.equal(result.stdout, '参数文字\n')
  assert.deepEqual(await drive.changes(), [{ path: '/work/out', text: '一\n二\n' }])
  const check = await command.execute(['-e', 'console.log(typeof fetch,typeof self,typeof WebAssembly,process.env.WHO)'], context)
  assert.equal(check.stdout, 'undefined undefined undefined 本地\n')
  for (const code of ['require("child_process")', 'require("fs").readFileSync("/data/secret")',
    'require("fs").writeFileSync("file","bad"); process.exit(2)', 'require("fs").writeFileSync("../bad","no")']) {
    const answer = await command.execute(['-e', code], context)
    assert.notEqual(answer.exitCode, 0)
    assert.deepEqual(await drive.changes(), [{ path: '/work/out', text: '一\n二\n' }])
  }
})

import { runScript } from './runtime.mjs'

test('both guests participate in shell pipelines without publishing failed writes', async () => {
  const request = async op => {
    if (op === 'list') return []
    if (op === 'read') return null
    throw Error('Unexpected operation: ' + op)
  }
  const command = 'printf "你好" | python3 -c \'import sys; print(sys.stdin.read()+"世界")\' | node -e \'console.log(require("fs").readFileSync(0).trim())\''
  const answer = await runScript(request, { command }, assets)
  assert.equal(answer.exitCode, 0, answer.stderr)
  assert.equal(answer.stdout, '你好世界\n')
  const file = await runScript(request, { command: 'python -c \'open("out","w").write("local")\' && cat out' }, assets)
  assert.equal(file.stdout, 'local')
  assert.deepEqual(file.changes, [{ path: '/work/out', text: 'local' }])
})
