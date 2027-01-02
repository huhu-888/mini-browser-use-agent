<template>
  <div class="value">
    <h3 v-if="label">{{ label }}</h3>
    <template v-for="(block, i) in blocks" :key="i">
      <p v-if="block.type === 'text'">{{ block.text }}</p>
      <ResultCode v-else :text="block.text" :language="block.language" />
    </template>
  </div>
</template>
<script setup lang="ts">
import { computed } from 'vue'
import ResultCode from './ResultCode.vue'
import { codeField, fieldLabel, resultBlocks } from '../resultLayout'
const props = defineProps<{ name: string; value: unknown }>()
const blocks = computed(() => resultBlocks(props.name, props.value))
const label = computed(() => {
  const first = blocks.value[0], codeOnly = blocks.value.length === 1 && first.type === 'code'
  return codeOnly && codeField.test(props.name) ? '' : fieldLabel(props.name)
})
</script>
<style scoped>
.value { min-width: 0; display: grid; grid-template-columns: minmax(0, 1fr); gap: 10px; overflow-wrap: anywhere; }
h3, p { margin: 0; color: var(--ink); font-size: 15px; }
h3 { font-size: 14px; font-weight: 600; letter-spacing: -0.005em; color: var(--muted); }
p { line-height: 1.82; white-space: pre-wrap; max-width: 80ch; }
@media (max-width: 700px) {
  p { font-size: 16px; line-height: 1.85; }
}
</style>
