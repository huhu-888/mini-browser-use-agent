<template>
  <button type="button" class="case-card" :disabled="disabled" @click="$emit('select', caseItem)">
    <span class="case-icon" :class="symbol.tone" aria-hidden="true"><el-icon><component :is="symbol.icon" /></el-icon></span>
    <span class="case-copy"><strong>{{ caseItem.title }}</strong><small>{{ domain }}</small></span>
    <el-icon class="case-arrow" aria-hidden="true"><ArrowRight /></el-icon>
  </button>
</template>
<script setup lang="ts">
import { computed } from 'vue'
import { ArrowRight, Collection, Document, Link, ChatLineSquare, ShoppingBag, Tickets } from '@element-plus/icons-vue'
import type { CaseItem } from '@contracts/types'
const props = defineProps<{ caseItem: CaseItem; disabled?: boolean }>()
defineEmits<{ select: [item: CaseItem] }>()
const symbols: Record<string, { icon: typeof Document; tone: string }> = {
  'page-title': { icon: Document, tone: 'page' }, 'book-list': { icon: Collection, tone: 'book' },
  'httpbin-links': { icon: Link, tone: 'link' }, quotes: { icon: ChatLineSquare, tone: 'quote' },
  'sauce-home': { icon: ShoppingBag, tone: 'shop' } }
const symbol = computed(() => symbols[props.caseItem.code] ?? { icon: Tickets, tone: 'page' })
const domain = computed(() => {
  try {
    return new URL(props.caseItem.startUrl).hostname
  } catch { return props.caseItem.description || props.caseItem.startUrl }
})
</script>
<style scoped>
.case-card { position: relative; display: flex; align-items: center; gap: 12px; width: 100%; min-height: 60px; margin: 0; padding: 10px 12px; border: 0;
  border-radius: 14px; background: transparent; color: var(--ink); font: inherit; font-size: 14px; text-align: left; cursor: pointer;
  overflow-wrap: anywhere; transition: background-color 0.16s ease; }
.case-card:hover:not(:disabled) { background: var(--hover); }
.case-card:disabled { opacity: 0.55; cursor: not-allowed; }
.case-icon { display: grid; place-items: center; flex: none; width: 36px; height: 36px; border-radius: 11px; background: var(--soft); color: var(--muted);
  font-size: 18px; transition: background-color 0.16s ease, color 0.16s ease; }
.case-icon .el-icon { font-size: 18px; }
.case-copy { display: grid; gap: 2px; flex: 1; min-width: 0; }
.case-copy strong { color: var(--ink); font-size: 14px; font-weight: 600; line-height: 1.4; letter-spacing: -0.01em; transition: color 0.16s ease; }
.case-card:hover:not(:disabled) .case-copy strong { color: var(--action-text); }
.case-copy small { display: block; overflow: hidden; color: var(--muted); font-size: 12px; line-height: 1.4; text-overflow: ellipsis; white-space: nowrap; }
.case-arrow { flex: none; color: var(--muted); font-size: 15px; opacity: 0.55; transition: transform 0.16s ease, color 0.16s ease, opacity 0.16s ease; }
.case-card:hover:not(:disabled) .case-arrow { transform: translateX(2px); color: var(--action-text); opacity: 1; }
@media (max-width: 700px) { .case-card { min-height: 64px; padding: 12px; } }
@media (prefers-reduced-motion: reduce) { .case-card, .case-icon, .case-arrow, .case-copy strong { transition: none; } }
</style>
