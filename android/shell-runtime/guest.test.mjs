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

test('QuickJS reads and writes raw bytes, typed slices and text without aliasing the original', async () => {
  const data = Buffer.from([...Array(256).keys()])
  const drive = fixture({ 'source.bin': { bytes: data.toString('base64') }, 'note': '\uFEFF中文', 'empty': '' })
  const [js] = javascriptCommands(drive)
  const result = await js.execute(['-e', [
    'const fs=require("fs"), {Buffer}=require("node:buffer");',
    'const data=fs.readFileSync("source.bin");',
    'console.log(Buffer.isBuffer(data),data.length,fs.statSync("note").size,fs.readFileSync("note",null).toString("hex"));',
    'data[0]=255;',
    'fs.writeFileSync("copy",data);',
    'fs.appendFileSync("copy",new Uint8Array([5,0,254,0,6]).subarray(1,4));',
    'fs.appendFileSync("copy","00ff","hex");',
    'fs.copyFileSync("source.bin","tmp");fs.renameSync("tmp","original");',
    'fs.writeFileSync("raw",fs.readFileSync("original","base64"),{encoding:"base64"});',
    'fs.writeFileSync("empty",Buffer.alloc(0));',
    'fs.writeFileSync("note",fs.readFileSync("note",{encoding:null}));',
  ].join('')], context)
  assert.equal(result.exitCode, 0, result.stderr)
  assert.equal(result.stdout, 'true 256 9 efbbbfe4b8ade69687\n')
  const edits = new Map((await drive.changes()).map(e => [e.path, Buffer.from(e.bytes, 'base64')]))
  assert.equal(edits.size, 3)
  assert.deepEqual(edits.get('/work/original'), data)
  assert.deepEqual(edits.get('/work/raw'), data)
  data[0] = 255
  assert.deepEqual(edits.get('/work/copy'), Buffer.concat([data, Buffer.from([0,254,0,0,255])]))
})

test('CPython edits an existing binary in place and preserves other bytes and unchanged files', async () => {
  const data = Buffer.from([...Array(256).keys()])
  const drive = fixture({ 'data': { bytes: data.toString('base64') }, 'note': '\uFEFF中文' })
  const [python] = pythonCommands(drive, assets)
  const result = await python.execute(['-c', [
    'from pathlib import Path',
    'assert Path("data").read_bytes() == bytes(range(256))',
    'with open("data","r+b") as f:',
    '    f.seek(30); f.write(bytes([255,0,255]))',
    'Path("copy").write_bytes(Path("data").read_bytes())',
    'Path("note").write_bytes(Path("note").read_bytes())',
  ].join('\n')], context)
  assert.equal(result.exitCode, 0, result.stderr)
  const edits = await drive.changes()
  assert.equal(edits.length, 2)
  data.set([255,0,255], 30)
  for (const edit of edits) assert.deepEqual(Buffer.from(edit.bytes, 'base64'), data, edit.path)
})

test('binary stdin, stdout, guest handoff and redirection preserve every byte', async () => {
  const data = Buffer.from([...Array(256).keys()])
  const request = async (op, path) => {
    if (op === 'list') return ['data']
    if (op === 'read' || op === 'readOptional') return path === '/work/data' ? { bytes: data.toString('base64') } : null
    throw Error(op)
  }
  const py = 'python -c \'import sys; sys.stdout.buffer.write(sys.stdin.buffer.read()[::-1])\''
  const js = 'node -e \'const fs=require("fs"); process.stdout.write(fs.readFileSync(0,null))\''
  const result = await runScript(request, { command: 'cat data | ' + py + ' | ' + js + ' > out' }, assets)
  assert.equal(result.exitCode, 0, result.stderr)
  assert.deepEqual(result.changes, [{ path: '/work/out', bytes: data.reverse().toString('base64') }])
})

test('CPython updates deflated Office package parts and retains embedded binary media', async () => {
  const drive = fixture()
  const [python] = pythonCommands(drive, assets)
  const run = async code => {
    const result = await python.execute(['-c', code.join('\n')], context)
    assert.equal(result.exitCode, 0, result.stderr)
  }
  const packages = [
    'from zipfile import ZipFile, ZIP_DEFLATED',
    'parts = [("note.docx","word/document.xml"),("book.xlsx","xl/worksheets/sheet1.xml")]',
  ]
  await run([...packages,
    'for name, path in parts:',
    '    with ZipFile(name, "w", ZIP_DEFLATED) as z:',
    '        z.writestr(path, "<t>before</t>")',
    '        z.writestr("media/blob.bin", bytes(range(256))*4)',
  ])
  await run([...packages,
    'for name, path in parts:',
    '    with ZipFile(name) as src, ZipFile("changed-"+name,"w",ZIP_DEFLATED) as dst:',
    '        for p in src.namelist():',
    '            data = src.read(p)',
    '            dst.writestr(p, data.replace(b"before","已更新".encode()) if p == path else data)',
  ])
  await run([...packages,
    'for name, path in parts:',
    '    with ZipFile("changed-"+name) as z:',
    '        assert z.testzip() is None',
    '        assert z.read(path).decode() == "<t>已更新</t>"',
    '        assert z.read("media/blob.bin") == bytes(range(256))*4',
  ])
  assert.equal((await drive.changes()).filter(edit => edit.bytes).length, 4)
})
