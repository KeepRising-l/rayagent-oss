<script setup>
import { computed, onBeforeUnmount } from 'vue'
import MarkdownBody from '../MarkdownBody.vue'
import MediaBlock from './MediaBlock.vue'
import DiagramBlock from './DiagramBlock.vue'
import QuizBlock from './QuizBlock.vue'
import SliderBlock from './SliderBlock.vue'
import TimelineBlock from './TimelineBlock.vue'
import ProgressBlock from './ProgressBlock.vue'
import HtmlBlock from './HtmlBlock.vue'
import LinkBlock from './LinkBlock.vue'
import SearchSources from './SearchSources.vue'
import { createContentParser } from '@/utils/streamingContent'
import { splitSearchSources } from '@/utils/contentBlocks'

const props = defineProps({ content: { type: String, default: '' }, streaming: Boolean, submitQuiz: Function })
const registry = Object.freeze({ markdown: MarkdownBody, image: MediaBlock, image_gallery: MediaBlock, diagram: DiagramBlock, quiz: QuizBlock, slider_demo: SliderBlock, timeline: TimelineBlock, progress: ProgressBlock, html_preview: HtmlBlock, link_card: LinkBlock })
const parser = createContentParser()
const envelope = computed(() => parser.parse(props.content, { streaming: props.streaming }))
const presentation = computed(() => splitSearchSources(envelope.value?.blocks || []))
onBeforeUnmount(() => parser.clear())
function bindings(block) {
  if (block.type === 'markdown') return { content: block.text, streaming: props.streaming }
  if (block.type === 'quiz') return { block, streaming: props.streaming, submit: props.submitQuiz }
  if (block.type === 'html_preview') return { block, streaming: props.streaming }
  return { block }
}
</script>

<template>
  <div v-if="envelope" class="content-blocks">
    <template v-for="block in presentation.body" :key="block.id">
      <component :is="registry[block.type]" v-if="registry[block.type]" v-bind="bindings(block)" />
    </template>
    <SearchSources :sources="presentation.sources" />
  </div>
  <MarkdownBody v-else :content="content" :streaming="streaming" />
</template>

<style>
.content-blocks { display: grid; gap: 18px; min-width: 0; max-width: 100%; overflow-wrap: anywhere; }
.rich-card { padding: 18px; border: 1px solid var(--border, #ddd); border-radius: 16px; min-width: 0; max-width: 100%; background: var(--panel-bg, #fff); color: var(--text, #171717); }
.rich-card h3, .rich-card p { margin: 0 0 10px; }
.rich-card h3 { font-size: 16px; }
.rich-card button { font: inherit; cursor: pointer; min-height: 40px; border: 1px solid var(--border, #ddd); border-radius: 9px; background: var(--bg-2, #fafafa); color: inherit; padding: 7px 12px; }
.rich-card button:disabled { opacity: .55; cursor: default; }
.rich-card :focus-visible { outline: 2px solid var(--text, #171717); outline-offset: 3px; }
.rich-note { font-size: 13px; color: var(--text-muted, #666); line-height: 1.6; }
.rich-error { color: var(--danger, #b42318); font-size: 13px; }
@media(max-width: 480px) { .rich-card { padding: 12px; border-radius: 12px; } }
</style>
