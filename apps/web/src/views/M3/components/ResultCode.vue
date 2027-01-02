<template>
  <div :class="json ? 'json-source' : 'snippet'">
    <div class="tools">
      <span>{{ language || '代码' }}</span>
      <button type="button" :aria-pressed="wrap" aria-label="代码自动换行" @click="wrap = !wrap">
        {{ wrap ? '原始行宽' : '自动换行' }}
      </button>
      <button type="button" @click="copy">
        <el-icon><Check v-if="copied" /><CopyDocument v-else /></el-icon>
        <span aria-live="polite">{{ copied ? '已复制' : '复制' }}</span>
      </button>
    </div>
    <pre tabindex="0" :class="{ wrap, numbered: lines, 'result-pre': saved }" :aria-label="language || '代码'"><template
      v-if="lines"><code v-for="(line, i) in lines" :key="i" :data-line="i + 1"><span
      v-for="(token, j) in line" :key="j" :class="token.type">{{ token.text }}</span></code></template><code v-else>{{ text }}</code></pre>
  </div>
</template>

<script setup lang="ts">
import { computed, ref, onUnmounted, watch } from 'vue'
import { Check, CopyDocument } from '@element-plus/icons-vue'
import { ElMessage } from 'element-plus'
import { jsonTokens } from '../resultLayout'

const props = defineProps<{ text: string; language?: string; saved?: boolean }>()
const json = computed(() => props.language?.toLowerCase() === 'json')
// 行号用 CSS 绘制，保留文本中的换行。超大结果避免生成过多 DOM 节点。
const lines = computed(() => {
  if (!json.value || props.text.length > 64_000) return null
  return props.text.split(/(?<=\n)/).map(jsonTokens)
})
const wrap = ref(true), copied = ref(false)
let timer: ReturnType<typeof setTimeout>
watch(() => props.text, () => { copied.value = false })
async function copy() {
  const text = props.text
  try {
    await navigator.clipboard.writeText(text)
    if (text !== props.text) return
    copied.value = true
    clearTimeout(timer)
    timer = setTimeout(() => { copied.value = false }, 1800)
  } catch { ElMessage.warning('无法访问剪贴板，请选中代码手动复制。') }
}
onUnmounted(() => clearTimeout(timer))
</script>

<style scoped>
.snippet, .json-source {
  border: 1px solid var(--line); border-radius: 12px; background: var(--alt); min-width: 0; overflow: hidden;
}
.tools {
  display: flex; align-items: center; gap: 2px; padding: 5px 6px 5px 14px;
  border-bottom: 1px solid var(--line); background: var(--soft); font-size: 12px;
}
.tools > span { margin-right: auto; min-width: 0; font-weight: 600; color: var(--muted); overflow-wrap: anywhere; }
button {
  color: var(--muted); font: inherit; display: inline-flex; gap: 5px; align-items: center; flex: none;
  background: transparent; border: 0; cursor: pointer; min-height: 32px; padding: 0 10px; border-radius: 7px;
}
button:hover { background: var(--hover); color: var(--action-text); }
button:focus-visible { box-shadow: var(--focus-ring); }
pre {
  padding: 14px 16px; scroll-margin-block-start: 160px; margin: 0; overflow: auto; white-space: pre;
  word-break: normal; tab-size: 4; font: 13px/1.7 var(--mono); color: var(--ink);
}
.json-source pre { max-height: min(60vh, 560px); scrollbar-width: thin; color: var(--muted); }
.json-source pre.numbered {
  position: relative; padding-left: 4.2em;
  background: linear-gradient(var(--line), var(--line)) 3.1em 0 / 1px 100% no-repeat local;
}
code[data-line]::before {
  content: attr(data-line); position: absolute; left: 0; width: 3.4em; padding-right: .9em;
  color: var(--muted); text-align: right; user-select: none; box-sizing: border-box;
  font-size: 12px; line-height: 1.85;
}
code { font: inherit; }
.wrap { white-space: pre-wrap; overflow-wrap: anywhere; }
.key { color: light-dark(#1357a4, #8ac1ff); }
.string { color: light-dark(#087052, #8edab4); }
.number { color: light-dark(#9c4616, #ffc089); }
.literal { color: light-dark(#7b3f9d, #d3a6ff); }
@media (max-width: 700px) {
  .tools { padding: 2px 4px 2px 12px; }
  button { min-height: 44px; font-size: 13px; }
  pre { padding: 12px; }
}
</style>
