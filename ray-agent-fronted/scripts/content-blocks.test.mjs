import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import { parseMessageContent, validBlock, validateEnvelope, safeContentUrl, readableContent, sliderValues, timelineTotals, diagramLayout, splitSearchSources } from '../src/utils/contentBlocks.js'
import { readChatEvents } from '../src/utils/chatEvents.js'

const fixture = JSON.parse(fs.readFileSync(new URL('./fixtures/content-blocks.json', import.meta.url), 'utf8'))
const fence = obj => '```ray-content\n' + JSON.stringify(obj) + '\n```\n'

test('shared v1 fixture covers every whitelisted renderer and roundtrips history', () => {
  assert.equal(fixture.blocks.length, 10)
  fixture.blocks.forEach(b => assert.ok(validBlock(b), b.type))
  const content = '开头 Markdown\n' + fence(fixture) + '\n收尾'
  const parsed = parseMessageContent(JSON.parse(JSON.stringify({ content })).content)
  assert.equal(parsed.blocks.length, 12)
  assert.equal(parsed.blocks.find(b => b.type === 'quiz').id, 'part0-quiz')
  assert.match(readableContent(content), /主观估计/)
  assert.match(readableContent(content), /安全|Vue 官方文档/)
})
test('legacy text and untagged JSON remain Markdown; malformed and unsupported data are preserved', () => {
  for (const text of ['## old answer', JSON.stringify(fixture), '```json\n'+JSON.stringify(fixture)+'\n```', '```ray-content\n{bad}\n```', fence({...fixture, version: 2})]) assert.equal(parseMessageContent(text), null)
  const bad = validateEnvelope({ version: 1, blocks: [{id:'x',type:'vue_template',text:'<script>bad()</script>'}] })
  assert.equal(bad.blocks[0].type, 'markdown')
  assert.match(bad.blocks[0].text, /vue_template/)
  assert.equal(validateEnvelope({version:1,blocks:Array(41).fill(fixture.blocks[0])}), null)
})

test('新旧搜索来源只保留标题和链接，表格与普通链接卡片保持原样', () => {
  const table = '| 球员 | 年龄 |\n| --- | --- |\n| 示例 | 41 |\n'
  const legacy = { id: 'source-0', type: 'link_card', title: '旧搜索来源', url: 'https://example.com/a', description: '很长的英文搜索摘录' }
  const current = { id: 'ref-1', type: 'link_card', source: 'web_search', title: '新搜索来源', url: 'https://example.com/b' }
  const regular = { id: 'article', type: 'link_card', title: '用户要求展示的文章', url: 'https://example.com/c', description: '保留这张普通卡片的说明' }
  const content = table + '\n' + fence({ version: 1, blocks: [legacy, current, regular] })
  const parsed = parseMessageContent(content)
  const result = splitSearchSources(parsed.blocks)
  assert.equal(result.sources.length, 2)
  assert.equal(result.body[0].text, table + '\n')
  assert.equal(result.body[1].description, regular.description)
  assert.equal(result.sources[0].url, legacy.url)
  assert.equal(result.sources[0].hostname, 'example.com')
  assert.equal(result.sources[0].description, undefined)
  assert.doesNotMatch(readableContent(content), /很长的英文搜索摘录/)
  assert.match(readableContent(content), /保留这张普通卡片的说明/)
  assert.match(readableContent(content), /旧搜索来源.*https:\/\/example.com\/a/)
})

test('搜索来源去重并校验 URL，流式完成前后来源身份保持一致', () => {
  const source = { id: 'source-0', type: 'link_card', source: 'web_search', title: '参考', url: 'https://example.com' }
  assert.ok(validBlock(source))
  assert.equal(validBlock({ ...source, source: 'unknown' }), false)
  const result = splitSearchSources([source, { ...source, id: 'source-1', url: 'https://example.com/' }, { ...source, id: 'source-2', url: 'javascript:alert(1)' }])
  assert.equal(result.sources.length, 1)
  const content = fence({ version: 1, blocks: [source] })
  assert.deepEqual(splitSearchSources(parseMessageContent(content, { streaming: true }).blocks).sources,
    splitSearchSources(parseMessageContent(content).blocks).sources)
})
test('streaming fences split across tokens show loading, complete snapshots restore interactive content', () => {
  const partial=parseMessageContent('你好\n```ray-content\n{"version":', {streaming:true})
  assert.match(partial.blocks.at(-1).text, /正在生成/)
  assert.equal(parseMessageContent('```ray-content\n{"version":'), null)
  assert.equal(parseMessageContent(fence(fixture),{streaming:true}).pending,true)
  assert.equal(parseMessageContent(fence(fixture)).blocks.length,10)
  const twice=parseMessageContent(fence(fixture)+fence(fixture))
  assert.notEqual(twice.blocks[0].id,twice.blocks[10].id)
})
test('strict URL, length, bounds, types and option/edge references are checked', () => {
  for(const url of ['javascript:alert(1)','data:image/svg+xml,<svg/>','/relative','//example.com','https://u:p@example.com','https://exa\nmple.com']) assert.equal(safeContentUrl(url),'')
  assert.equal(safeContentUrl('https://example.com/'),'https://example.com/')
  const mutate = (type, patch) => ({...fixture.blocks.find(b=>b.type===type),...patch})
  for(const b of [mutate('progress',{value:101}),mutate('progress',{basis:'guess'}),mutate('slider_demo',{step:0}),mutate('slider_demo',{operation:'eval'}),mutate('quiz',{selectedOptionId:'unknown'}),mutate('quiz',{submitted:true}),mutate('diagram',{edges:[{from:'fake',to:'q'}]}),mutate('html_preview',{html:'x'.repeat(60001)}),mutate('markdown',{text:1}),mutate('timeline',{phases:[{label:'x',durationMs:-1}]}),mutate('link_card',{url:'javascript:alert(1)'})]) assert.equal(validBlock(b),false, b.type)
})
test('slider output and chart use the same array; timeline uses sum/max', () => {
  const slider=fixture.blocks.find(b=>b.type==='slider_demo')
  assert.deepEqual(sliderValues(slider,3),[6,12,18,24])
  assert.deepEqual(sliderValues({...slider,operation:'add'},-2),[0,2,4,6])
  assert.deepEqual(timelineTotals(fixture.blocks.find(b=>b.type==='timeline').phases),{sequential:5000,parallel:3000})
})
test('diagram branches share a layer, and cyclic graphs terminate safely',()=>{
  const layout=diagramLayout(fixture.blocks.find(b=>b.type==='diagram'))
  assert.equal(layout.positions.v.y,layout.positions.k.y)
  assert.notEqual(layout.positions.v.x,layout.positions.k.x)
  assert.ok(layout.positions.r.y > layout.positions.v.y)
  const cyclic=diagramLayout({nodes:[{id:'a',label:'A'},{id:'b',label:'B'}],edges:[{from:'a',to:'b'},{from:'b',to:'a'}]})
  assert.equal(cyclic.nodes.length,2)
  assert.ok(Number.isFinite(cyclic.height))
})
test('real SSE reader preserves fragmented UTF-8, citations, final structured snapshot, errors and legacy delta',async()=>{
  const wire=[{session_id:2},{content:'中文🙂'},{citations:[{documentId:3}]},{message:{id:42,content:fence(fixture)}},{done:true},{error:'可读错误'}].map(e=>'data: '+JSON.stringify(e)+'\r\n\r\n').join('')+'data: 旧服务文本'
  const bytes=new TextEncoder().encode(wire),events=[]
  const stream=new ReadableStream({start(c){for(let i=0;i<bytes.length;i+=3)c.enqueue(bytes.slice(i,i+3));c.close()}})
  await readChatEvents(stream.getReader(), e=>events.push(e))
  assert.deepEqual(events.map(e=>e.type),['session','delta','citations','message','done','error','delta'])
  assert.equal(events[1].content,'中文🙂')
  assert.equal(events[3].message.id,42)
  assert.equal(parseMessageContent(events[3].message.content).blocks.length,10)
  assert.equal(events.at(-1).content,'旧服务文本')
})
