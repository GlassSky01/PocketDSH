import { test } from 'node:test'
import assert from 'node:assert/strict'
import { typescript } from './typescript.mjs'
typescript()

let stored = '[]'
globalThis.localStorage = {
  getItem: () => stored,
  setItem: (_, value) => {stored=value},
}
const {activePlugins,setPlugin,parsePlugin} = await import('../src/services/agentPlugins.ts')
const tool = {
  name:'add', description:'Add numbers', body:'return args.a+args.b',
  inputSchema:{type:'object',properties:{a:{type:'number'},b:{type:'number'}},required:['a','b']},
}
const plugin = {version:1,id:'demo',scopes:['main'],tools:[tool]}

test('plugin registry scopes, disables, updates and removes tools without widening workspace access', () => {
  assert.deepEqual(parsePlugin(JSON.stringify(plugin)),plugin)
  const item = {plugin, workspace:'private', enabled:false}
  assert.equal(setPlugin(null,item),true)
  assert.deepEqual(activePlugins('private'),[])
  assert.equal(setPlugin(null,item),false)
  assert.equal(setPlugin('demo',{...item,enabled:true}),true)
  assert.deepEqual(activePlugins(),[])
  assert.deepEqual(activePlugins('different'),[])
  assert.deepEqual(activePlugins('private'),[{...plugin,workspace:'private'}])
  assert.equal(setPlugin('demo'),true)
  assert.deepEqual(activePlugins('private'),[])
  assert.equal(stored,'[]')
})

test('invalid plugin definitions never reach Android', () => {
  for (const patch of [
    {id:'../foo'}, {id:''}, {version:2}, {order:2000}, {runtime:'a'.repeat(4097)}, {scopes:[]},
    {scopes:['invalid']}, {scopes:['main','main']},{tools:[]},{tools:[tool,tool]},
    {tools:[{...tool,inputSchema:{type:'object',properties:{a:{pattern:'unsafe'}}}}]},
    {tools:[{...tool,inputSchema:{type:'object',required:[1]}}]},
    {tools:[{...tool,body:''}]}, {tools:[{...tool,name:'-bad'}]}, {token:'invalid'},
  ]) {
    assert.equal(parsePlugin(JSON.stringify({...plugin,...patch})),null)
  }
  assert.equal(parsePlugin('.'),null)
})
