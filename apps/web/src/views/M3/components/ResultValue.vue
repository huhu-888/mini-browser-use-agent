<template>
  <div class="value">
    <h3 v-if="label">{{ label }}</h3>
    <template v-for="(block, i) in blocks" :key="i">
      <p v-if="block.type === 'text'">{{ block.text }}</p>
      <div v-else class="snippet">
        <div class="tools">
          <span>{{ block.language || '代码' }}</span>
          <button type="button" aria-label="代码自动换行" :aria-pressed="wrap[i] !== false" @click="wrap[i] = wrap[i] === false">
            {{ wrap[i] === false ? '自动换行' : '原始行宽' }}
          </button>
          <button type="button" @click="copy(block.text, i)">
            <el-icon><Check v-if="copied === i" /><CopyDocument v-else /></el-icon>
            <span aria-live="polite">{{ copied === i ? '已复制' : '复制' }}</span>
          </button>
        </div>
        <pre tabindex="0" :aria-label="block.language || label || '代码'" :class="{ wrap: wrap[i] !== false }"><code>{{ block.text }}</code></pre>
      </div></template>
  </div>
</template>
<script setup lang="ts">
import { computed, ref, onUnmounted } from 'vue'
import { Check, CopyDocument } from '@element-plus/icons-vue'
import { ElMessage } from 'element-plus'
import { codeField, fieldLabel, resultBlocks } from '../resultLayout'
const props = defineProps<{ name: string; value: unknown }>()
const blocks = computed(() => resultBlocks(props.name, props.value))
const label = computed(() => {
  const first = blocks.value[0], codeOnly = blocks.value.length === 1 && first.type === 'code'
  return codeOnly && codeField.test(props.name) ? '' : fieldLabel(props.name)
})
const wrap = ref<Record<number, boolean>>({}), copied = ref<number>()
let timer: ReturnType<typeof setTimeout>
async function copy(text: string, index: number) {
  try {
    await navigator.clipboard.writeText(text)
    copied.value = index
    clearTimeout(timer)
    timer = setTimeout(() => { copied.value = undefined }, 1800)
  } catch { ElMessage.warning('无法访问剪贴板，请选中代码手动复制。') }
}
onUnmounted(() => clearTimeout(timer))
</script>
<style scoped>
.value { min-width: 0; display: grid; grid-template-columns: minmax(0, 1fr); gap: 10px; overflow-wrap: anywhere; }
h3, p { margin: 0; color: var(--ink); font-size: 15px; }
h3 { font-size: 14px; font-weight: 600; letter-spacing: -0.005em; color: var(--muted); }
p { line-height: 1.82; white-space: pre-wrap; max-width: 80ch; }
.snippet { border: 1px solid var(--line); border-radius: 14px; background: var(--soft); min-width: 0; overflow: hidden; }
.tools { display: flex; align-items: center; gap: 2px; padding: 6px 8px 6px 14px; background: transparent; border-bottom: 1px solid var(--line);
  font-size: 12px; }
.tools > span { margin-right: auto; min-width: 0; font-weight: 650; letter-spacing: 0.02em; color: var(--muted); text-transform: capitalize; }
button { color: var(--muted); font: inherit; display: inline-flex; gap: 5px; align-items: center; flex: none; background: transparent; border: 0;
  cursor: pointer; min-height: 32px; padding: 0 10px; border-radius: 999px; transition: background 0.16s ease, color 0.16s ease; }
button:hover { background: var(--hover); color: var(--action-text); }
button:focus-visible { outline: none; box-shadow: var(--focus-ring); }
pre { padding: clamp(12px, 1.1vw, 18px); scroll-margin-block-start: 160px; margin: 0; overflow-x: auto; white-space: pre; word-break: normal; tab-size: 4;
  font: 13px/1.7 var(--mono); color: var(--ink); background: transparent; }
code { font: inherit; }
.wrap { white-space: pre-wrap; overflow-wrap: anywhere; }
@media (max-width: 700px) {
  p { font-size: 16px; line-height: 1.85; }
  .tools { padding: 3px 4px 3px 12px; }
  button { min-height: 44px; padding: 0 11px; font-size: 13px; }
  pre { font-size: 13px; line-height: 1.75; }
}
</style>
