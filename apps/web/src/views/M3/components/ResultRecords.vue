<template>
  <section class="records" :aria-label="label">
    <div class="toolbar">
      <div v-if="pages.length > 1" class="pages" role="group" aria-label="来源页">
        <button v-for="p in pages" :key="p.name" type="button" :aria-pressed="p === page" @click="selected = p.name">
          {{ fieldLabel(p.name) }}<span class="count" :class="{ zero: !p.total }">{{ p.total }}</span>
        </button>
      </div>
      <h3 v-else>{{ label }}<span class="count">{{ page.total }} 条</span></h3>
      <div class="switch" role="group" aria-label="显示方式">
        <button type="button" :aria-pressed="!raw" @click="raw = false">
          <el-icon><Grid /></el-icon>{{ !page.total || columns.length ? '表格' : '列表' }}
        </button>
        <button type="button" :aria-pressed="raw" @click="raw = true">
          <span aria-hidden="true">{ }</span>JSON
        </button>
      </div>
    </div>
    <ResultCode v-if="raw" language="JSON" :text="JSON.stringify(page.items, null, 2)" />
    <p v-else-if="!page.total" class="empty">{{ label }}没有返回记录</p>
    <template v-else>
      <div v-if="columns.length" class="grid">
        <table :aria-label="label" :class="{ wide: columns.length > 2 }">
          <thead><tr>
            <th scope="col" class="index" aria-label="序号">#</th>
            <th v-for="col in columns" :key="col.key" scope="col" :class="{ numeric: col.numeric }" :title="col.key">
              {{ col.label }}
            </th>
          </tr></thead>
          <tbody>
            <tr v-for="(row, index) in visible" :key="index">
              <td class="index">{{ index + 1 }}</td>
              <td v-for="col in columns" :key="col.key" :class="{ numeric: col.numeric }" :data-label="col.label">{{ row[col.key] ?? '—' }}</td>
            </tr>
          </tbody>
        </table>
        <button v-if="page.rows.length > limit" type="button" class="more" :aria-expanded="expanded" @click="expanded = !expanded">
          {{ expanded ? '收起' : '展开其余 ' + (page.rows.length - limit) + ' 条' }}
          <el-icon><ArrowUp v-if="expanded" /><ArrowDown v-else /></el-icon>
        </button>
      </div>
      <template v-else>
        <section v-for="(row, index) in page.rows" :key="index" class="answer-row">
          <strong v-if="page.rows.length > 1">第 {{ index + 1 }} 条</strong>
          <ResultValue v-for="(value, name) in row" :key="name" :name="name" :value="value" />
        </section>
      </template>
      <small v-if="page.total > page.rows.length">预览最多显示 100 条，切换到 JSON 可查看全部 {{ page.total }} 条。</small>
    </template>
  </section>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ArrowDown, ArrowUp, Grid } from '@element-plus/icons-vue'
import { fieldLabel, numericColumn, type RecordPage } from '../resultLayout'
import ResultCode from './ResultCode.vue'
import ResultValue from './ResultValue.vue'

const props = defineProps<{ pages: RecordPage[]; books: boolean }>()
const selected = ref<string>(), raw = ref(false), expanded = ref(false)
const page = computed(() => props.pages.find(p => p.name === selected.value) ?? props.pages[0])
const label = computed(() => fieldLabel(page.value.name) || '任务结果')
const columns = computed(() => page.value.columns.map(key => ({
  key, label: props.books && key === 'title' ? '书名' : fieldLabel(key),
  numeric: numericColumn(page.value, key),
})))
const limit = 8
const visible = computed(() => expanded.value ? page.value.rows : page.value.rows.slice(0, limit))
watch(() => page.value.name, () => { expanded.value = false })
</script>

<style scoped>
.records { min-width: 0; display: grid; grid-template-columns: minmax(0, 1fr); gap: 12px; }
.toolbar, .pages, .switch, h3, button { display: flex; align-items: center; }
.toolbar { flex-wrap: wrap; gap: 10px; justify-content: space-between; }
h3 { margin: 0; gap: 8px; font-size: 15px; font-weight: 600; overflow-wrap: anywhere; }
button {
  border: 0; background: transparent; color: var(--muted); font: inherit; font-size: 13px;
  gap: 6px; cursor: pointer; justify-content: center; white-space: nowrap;
}
button:hover { color: var(--action-text); }
button:focus-visible { outline: 2px solid var(--action-text); outline-offset: -2px; }
.pages { gap: 18px; max-width: 100%; overflow-x: auto; scrollbar-width: thin; }
.pages button { flex-shrink: 0; min-height: 36px; padding: 2px 1px 0; border-bottom: 2px solid transparent; font-size: 14px; }
.pages button[aria-pressed=true] { color: var(--action-text); border-color: currentColor; font-weight: 600; }
.count { font-size: 12px; line-height: 20px; font-variant-numeric: tabular-nums; font-weight: 500; padding: 0 7px; white-space: nowrap; border-radius: 7px; background: var(--soft); color: var(--muted); }
[aria-pressed=true] .count { color: inherit; background: var(--action-soft); }
.switch { margin-left: auto; padding: 3px; border-radius: 10px; background: var(--soft); }
.switch button { padding: 0 12px; border-radius: 7px; min-height: 28px; font-size: 12px; font-weight: 500; }
.switch button span { font: 600 11px var(--mono); letter-spacing: -1px; }
.switch button[aria-pressed=true] { color: var(--ink); background: var(--raised); box-shadow: 0 1px 4px #0002, 0 0 0 1px var(--line); }
.empty, .grid { border: 1px solid var(--line-strong); border-radius: 13px; overflow: hidden; }
.empty { padding: 32px 12px; margin: 0; text-align: center; background: var(--alt); color: var(--muted); font-size: 14px; }
table { width: 100%; text-align: left; border-collapse: collapse; color: var(--ink); font-size: 14px; }
th, td { padding: 11px 16px; line-height: 1.5; white-space: pre-wrap; overflow-wrap: anywhere; }
th { background: var(--soft); color: var(--muted); font-size: 13px; font-weight: 550; }
td { border-top: 1px solid var(--line); }
tbody tr:hover { background: var(--alt); }
.index, .numeric { font-variant-numeric: tabular-nums; }
.index { width: 3em; padding-right: 6px; text-align: right; color: var(--muted); font-size: 13px; }
.numeric { text-align: right; }
td.numeric { font-weight: 550; }
td:last-child, th:last-child { padding-right: 20px; }
.more { min-height: 40px; width: 100%; border-top: 1px solid var(--line); color: var(--action-text); font-weight: 500; }
.more:hover { background: var(--soft); }
.answer-row { display: grid; min-width: 0; gap: 16px; }
.answer-row + .answer-row { padding-top: 16px; border-top: 1px solid var(--line); }
.answer-row > strong, small { color: var(--muted); font-size: 13px; }
@container (max-width: 520px) {
  .toolbar { flex-wrap: nowrap; gap: 8px; }
  .pages { gap: 10px; min-width: 0; }
  .pages button { font-size: 13px; gap: 4px; word-spacing: -2px; }
  .pages .count { font-size: 11px; padding: 0 5px; }
  .switch { flex: none; }
  .switch button { padding-inline: 8px; }
  .switch button :is(.el-icon, span) { display: none; }
  th, td, td:last-child, th:last-child { padding: 10px; }
  .index { padding: 10px 0 10px 6px; width: 2em; }
  .wide, .wide tbody, .wide tr { display: block; }
  .wide thead, .wide .index { position: absolute; clip-path: inset(50%); width: 1px; height: 1px; overflow: hidden; }
  .wide tr { padding: 8px 0; }
  .wide tr + tr { border-top: 1px solid var(--line); }
  .wide td:not(.index) { display: grid; grid-template-columns: 30% 1fr; text-align: left; gap: 12px; border: 0; padding: 5px 12px; }
  .wide td:not(.index)::before { content: attr(data-label); color: var(--muted); }
}
@container (max-width: 310px) {
  .pages .zero { display: none; }
  .pages { gap: 7px; }
}
@media (max-width: 700px) {
  .pages button, .more { min-height: 44px; }
  .switch button { min-height: 38px; }
}
</style>
