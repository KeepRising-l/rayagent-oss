import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import { parseMessageContent } from '../src/utils/contentBlocks.js'
import { createContentParser } from '../src/utils/streamingContent.js'
import { createChatEventBatcher } from '../src/utils/chatEventBatcher.js'
import { readChatEvents } from '../src/utils/chatEvents.js'
import { createTextCache } from '../src/utils/textCache.js'

const fixture = JSON.parse(fs.readFileSync(new URL('./fixtures/content-blocks.json', import.meta.url), 'utf8'))
const fence = value => '```ray-content\n' + JSON.stringify(value) + '\n```\n'
function clock() {
  let next = 0
  const timers = new Map()
  return {
    timers,
    schedule(fn, ms) { assert.equal(ms, 32); timers.set(++next, fn); return next },
    cancel(id) { timers.delete(id) },
    tick() { for (const [id, fn] of [...timers]) { timers.delete(id); fn() } },
  }
}

test('status and timing events preserve text order and accept only numeric timing fields', async () => {
  const frames = [
    {status:'preparing'}, {status:'generating'}, {status:'thinking'}, {content:'答案'},
    {metrics:{routingMs:0,preparationMs:5,firstModelEventMs:20,firstContentMs:50,generationFirstContentMs:45,totalMs:80,secret:'ignore'}},
    {metrics:{routingMs:'bad',preparationMs:-3,firstContentMs:null,totalMs:0}}, {done:true},
  ]
  const bytes = new TextEncoder().encode(frames.map(f=>'data: '+JSON.stringify(f)+'\n\n').join(''))
  const events=[]
  await readChatEvents(new Response(bytes).body.getReader(),e=>events.push(e))
  assert.deepEqual(events.map(e=>e.type),['status','status','status','delta','metrics','metrics','done'])
  assert.equal(events[2].status,'thinking')
  assert.equal(events[3].content,'答案')
  assert.deepEqual(events[4].metrics,{routingMs:0,preparationMs:5,firstModelEventMs:20,firstContentMs:50,generationFirstContentMs:45,totalMs:80})
  assert.deepEqual(events[5].metrics,{totalMs:0})
})

test('first delta is immediate; bursts merge without delaying metadata or changing order', () => {
  const time = clock(), events = []
  const batch = createChatEventBatcher(e => events.push(e), time)
  batch.push({type:'session',sessionId:1})
  batch.push({type:'delta',content:'首字'})
  for (let i=0;i<1000;i++) batch.push({type:'delta',content:'字'})
  assert.equal(events.length,2)
  assert.equal(time.timers.size,1)
  time.tick()
  assert.equal(events.length,3)
  assert.equal(events[2].content,'字'.repeat(1000))
  batch.push({type:'delta',content:'引用前'})
  batch.push({type:'citations',citations:[{documentId:7}]})
  batch.push({type:'delta',content:'快照前'})
  batch.push({type:'message',message:{id:2,content:'权威快照'}})
  batch.push({type:'done'})
  batch.close(); time.tick()
  assert.deepEqual(events.map(e=>e.type),['session','delta','delta','delta','citations','delta','message','done'])
  assert.equal(time.timers.size,0)
})

test('EOF, errors and aborts flush pending text exactly once; queues are response-local and bounded', () => {
  const time = clock(), left = [], right = []
  const a = createChatEventBatcher(e=>left.push(e),{...time,maxChars:4})
  const b = createChatEventBatcher(e=>right.push(e),time)
  a.push({type:'delta',content:'A'}); b.push({type:'delta',content:'B'})
  a.push({type:'delta',content:'1234'})
  assert.equal(left.at(-1).content,'1234')
  b.push({type:'delta',content:'最后收到的字'})
  b.close(); b.close(); b.push({type:'delta',content:'不再接收'}); time.tick()
  assert.equal(right.map(e=>e.content).join(''),'B最后收到的字')
  a.push({type:'delta',content:'出错前'})
  a.push({type:'error',message:'失败'}); a.close()
  assert.deepEqual(left.slice(-2).map(e=>e.type),['delta','error'])
})

test('reader failure still preserves received text and clears the scheduled update', async () => {
  const time = clock(), events = []
  const batch = createChatEventBatcher(e=>events.push(e),time)
  let count=0
  const reader={
    async read(){if(count++)throw new DOMException('stopped','AbortError');return {done:false,value:new TextEncoder().encode('data: {"content":"首字"}\n\ndata: {"content":"保留的分片"}\n\n')}},
    async cancel(){},
  }
  await assert.rejects(async()=>{try{await readChatEvents(reader,batch.push)}finally{batch.close()}},{name:'AbortError'})
  time.tick()
  assert.equal(events.map(e=>e.content).join(''),'首字保留的分片')
  assert.equal(time.timers.size,0)
})

test('completed blocks retain identity across thousands of appended fragments and final snapshots', () => {
  const parser = createContentParser()
  const prefix='前文\n'+fence(fixture)
  const first=parser.parse(prefix,{streaming:true})
  let source=prefix
  for(let i=0;i<2000;i++) {
    source += '后续文字'
    const next=parser.parse(source,{streaming:true})
    first.blocks.forEach((block,index)=>assert.equal(next.blocks[index],block))
  }
  const final=parser.parse(source)
  first.blocks.forEach((block,index)=>assert.equal(final.blocks[index],block))
  assert.equal(parser.stats.decodedFences,1)
  assert.deepEqual(final,parseMessageContent(source))
  assert.equal(parser.parse(source),final)
})

test('rewritten snapshots and quiz state invalidate changed fences while preserving other blocks', () => {
  const parser=createContentParser()
  const diagram={version:1,blocks:[fixture.blocks.find(b=>b.type==='diagram')]}
  const quiz={version:1,blocks:[fixture.blocks.find(b=>b.type==='quiz')]}
  const first=parser.parse(fence(diagram)+fence(quiz),{streaming:true})
  const updated=structuredClone(quiz);updated.blocks[0].submitted=true;updated.blocks[0].selectedOptionId='b'
  const next=parser.parse(fence(diagram)+fence(updated))
  assert.equal(next.blocks[0],first.blocks[0])
  assert.notEqual(next.blocks[1],first.blocks[1])
  assert.equal(next.blocks[1].selectedOptionId,'b')
  assert.equal(parser.stats.decodedFences,3)
  assert.equal(parser.parse('普通 Markdown'),null)
  parser.clear()
  assert.equal(parser.parse('短消息'),null)
})

test('incremental grammar matches the existing final parser for fragmented and malformed input', () => {
  const cases=[
    '普通 Markdown',fence(fixture), '开头\n'+fence(fixture)+'尾部',
    fence(fixture).replaceAll('\n','\r\n'),fence(fixture).trimEnd(),
    '```ray-content\n{bad}\n```\n'+fence(fixture),
    '```ray-content\n{"version":2,"blocks":[]}\n```\n'+fence(fixture),
    '开头\n```ray-content\n{"version":',fence(fixture)+'```ray-content\n{bad',
    fence({version:1,blocks:[{id:'x',type:'unknown',text:'保留'}]}),
    '```ray-content \t\n'+JSON.stringify(fixture)+'\n``` \t\n结尾',
  ]
  for(const source of cases) for(const step of [1,7,128]) {
    const parser=createContentParser()
    for(let end=step;end<source.length;end+=step)parser.parse(source.slice(0,end),{streaming:true})
    assert.deepEqual(parser.parse(source),parseMessageContent(source),source.slice(0,50))
  }
})

test('incomplete EOF fences are tentative, and oversize content drops the cache safely',()=>{
  const parser=createContentParser()
  const source=fence(fixture).trimEnd()
  assert.match(parser.parse(source,{streaming:true}).blocks.at(-1).text,/正在生成/)
  assert.equal(parser.stats.decodedFences,0)
  assert.equal(parser.parse(source+'\n',{streaming:true}).blocks.length,10)
  assert.equal(parser.stats.decodedFences,1)
  assert.equal(parser.parse('x'.repeat(300001)),null)
  assert.equal(parser.parse(fence(fixture)).blocks.length,10)
  assert.equal(parser.stats.decodedFences,2)
})

test('completed text cache limits retained characters as well as entry count',()=>{
  const cache=createTextCache({maxEntries:2,maxChars:12})
  cache.set('a','111');cache.set('b','222')
  assert.equal(cache.get('a'),'111')
  cache.set('c','333')
  assert.equal(cache.get('b'),undefined)
  cache.set('long','123456789')
  assert.equal(cache.get('long'),undefined)
  assert.equal(cache.get('a'),'111')
  cache.set('a','12345678')
  assert.equal(cache.get('c'),undefined)
  assert.equal(cache.get('a'),'12345678')
})
