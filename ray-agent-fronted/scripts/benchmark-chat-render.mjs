import fs from 'node:fs'
import { performance } from 'node:perf_hooks'
import assert from 'node:assert/strict'
import { parseMessageContent } from '../src/utils/contentBlocks.js'
import { createContentParser } from '../src/utils/streamingContent.js'
import { createChatEventBatcher } from '../src/utils/chatEventBatcher.js'

const fixture=JSON.parse(fs.readFileSync(new URL('./fixtures/content-blocks.json',import.meta.url),'utf8'))
const prefix=Array.from({length:4},()=> '```ray-content\n'+JSON.stringify(fixture)+'\n```\n').join('')
const tail='后续文字与 Markdown 内容。\n'.repeat(2500)
const sources=[prefix]
for(let i=32;i<tail.length;i+=32)sources.push(prefix+tail.slice(0,i))
sources.push(prefix+tail)
function measure(incremental) {
  const parser=createContentParser()
  const run=incremental ? s=>parser.parse(s,{streaming:true}) : s=>parseMessageContent(s,{streaming:true})
  const start=performance.now()
  let first, last
  for(const source of sources){last=run(source);first ||= last}
  const elapsed=performance.now()-start
  return {ms:elapsed,decodedFences:incremental ? parser.stats.decodedFences : sources.length*4,stableFirstBlock:first.blocks[0]===last.blocks[0],last}
}
measure(false);measure(true)
const baseline=Array.from({length:5},()=>measure(false))
const optimized=Array.from({length:5},()=>measure(true))
assert.deepEqual(optimized[0].last,baseline[0].last)
assert.equal(optimized[0].stableFirstBlock,true)
const median=values=>Number(values.map(v=>v.ms).sort((a,b)=>a-b)[2].toFixed(2))
// Simulated 1ms producer with a deterministic 32ms consumer window, independent of machine speed.
let clock=0, next=0, delivered=0
const timers=new Map()
const batch=createChatEventBatcher(()=>delivered++,{schedule:(fn,delay)=>{timers.set(++next,{fn,at:clock+delay});return next},cancel:id=>timers.delete(id)})
for(let i=0;i<1000;i++) {
  batch.push({type:'delta',content:'字'})
  clock++
  for(const [id,task] of [...timers])if(task.at<=clock){timers.delete(id);task.fn()}
}
batch.close()
console.log(JSON.stringify({
  scope:'Node parser microbenchmark; not browser FPS or low-end phone measurements',
  node:process.version,
  input:{characters:sources.at(-1).length,updates:sources.length,completedBlocks:40},
  baseline:{medianMs:median(baseline),decodedFences:baseline[0].decodedFences,stableFirstBlock:baseline[0].stableFirstBlock},
  optimized:{medianMs:median(optimized),decodedFences:optimized[0].decodedFences,stableFirstBlock:optimized[0].stableFirstBlock},
  batching:{incomingDeltas:1000,uiDeltaCallbacks:delivered,firstDeltaImmediate:true,simulatedIntervalMs:1,batchDelayMs:32},
},null,2))
