import test from 'node:test'
import assert from 'node:assert/strict'
import { runScript } from './runtime.mjs'

const files = {
  '/work/lib/items.sh': 'items() { for x in "$@"; do echo "item:$x"; done; }\n',
  '/work/hello.sh': '#!/bin/sh\nsource ./lib/items.sh\nitems "$@"\n',
  '/work/data.json': '[{"a":1},{"a":3}]\n',
  '/work/a.txt': 'one\ntwo\nthree\n',
  '/work/b.txt': 'four\nfive\nsix\n',
}
async function request(op, path) {
  assert.ok(path.startsWith('/work') || path.startsWith('/home/user/.dsh'))
  if (op === 'list') return path === '/work' ? ['lib/', 'hello.sh', 'data.json', 'a.txt', 'b.txt'] : path === '/work/lib' ? ['items.sh'] : []
  if (op === 'read') return files[path] ?? null
  assert.fail('Unexpected request: ' + op)
}

test('shell files, sourcing, arguments, inherited environment and nested interpreters stay virtual', async () => {
  for (const prefix of ['bash hello.sh', 'sh ./hello.sh', './hello.sh']) {
    const result = await runScript(request, { command: prefix + ' "one two" "$THREE"', env: { THREE: '3' } })
    assert.equal(result.exitCode, 0, prefix + ' ' + result.stderr)
    assert.equal(result.stdout, 'item:one two\nitem:3\n')
    assert.deepEqual(result.changes, [])
  }
  const answer = await runScript(request, { command: 'sh -c "printf hi > saved.txt" && cat saved.txt' })
  assert.equal(answer.stdout, 'hi')
  assert.deepEqual(answer.changes, [{ path: '/work/saved.txt', text: 'hi' }])
})

test('browser data and text commands include pipelines, regex, work files and checksums', async () => {
  for (const [command, text] of [
    ["jq -r '.[].a' data.json", '1\n3\n'],
    ["sed -n '2,3p' a.txt | nl -ba | awk '{print $2}'", 'two\nthree\n'],
    ["paste -d: a.txt b.txt | head -2", 'one:four\ntwo:five\n'],
    ["printf 'a b c' | xargs -n 1 echo", 'a\nb\nc\n'],
    ["rg -n 'tw[o]' a.txt", '2:two\n'],
    ['printf abc | sha256sum | cut -c 1-8', 'ba7816bf\n'],
    ["seq 3 | awk '{s += $1} END {print s}'", '6\n'],
    ['printf hi | base64 | base64 -d', 'hi'],
    ['cat a.txt | tee out.txt | tac', 'three\ntwo\none\n'],
  ]) {
    const result = await runScript(request, { command })
    assert.equal(result.exitCode, 0, command + '\n' + result.stderr)
    assert.equal(result.stdout, text, command)
  }
})

test('binary redirection keeps bytes and shell failures discard all changes', async () => {
  const data = Buffer.from([...Array(256).keys()]).toString('base64')
  const result = await runScript(request, { command: 'echo ' + data + ' | base64 -d > binary && cp binary copy && base64 copy' })
  assert.equal(result.exitCode, 0, result.stderr)
  assert.equal(result.stdout.replace(/\s/g, ''), data)
  assert.deepEqual(result.changes, [{ path: '/work/binary', bytes: data }, { path: '/work/copy', bytes: data }])
  const failed = await runScript(request, { command: 'echo ' + data + ' | base64 -d > binary; false' })
  assert.notEqual(failed.exitCode, 0)
  assert.deepEqual(failed.changes, [])
})

test('shell execution rejects escapes, host executables and failed script changes', async () => {
  const denied = await runScript(request, { command: 'sh -c "echo test > /outside"' })
  assert.notEqual(denied.exitCode, 0)
  assert.deepEqual(denied.changes, [])
  for (const command of ['sh -c id', '/system/bin/sh -c id', 'cat /data/app/private', 'curl https://example.invalid', 'echo no > file; false']) {
    const result = await runScript(request, { command })
    assert.notEqual(result.exitCode, 0, command)
    assert.deepEqual(result.changes, [])
  }
})
