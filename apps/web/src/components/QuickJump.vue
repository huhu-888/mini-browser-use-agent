<template>
  <button
    type="button"
    class="quick-launch"
    aria-label="快速前往"
    aria-haspopup="dialog"
    :aria-expanded="opened"
    title="快速前往"
    @click="show"
  >
    <StudioIcon name="search" />
    <span>快速前往</span>
    <kbd v-if="canShortcut">{{ shortcut }}</kbd>
  </button>
  <el-dialog
    v-model="opened"
    class="jump-sheet"
    title="快速前往"
    width="480px"
    append-to-body
    destroy-on-close
    @opened="field?.focus()"
  >
    <el-input
      ref="field"
      v-model="query"
      clearable
      placeholder="搜索页面或新建操作"
      aria-label="查找入口"
      :prefix-icon="Search"
      @keydown.down.prevent="move(1)"
      @keydown.up.prevent="move(-1)"
      @keydown.enter.prevent="chooseCurrent"
    />
    <div class="choices" role="group" aria-label="页面与操作">
      <button
        v-for="(link, i) in filtered"
        :key="link.url"
        type="button"
        :class="{ highlight: i === current }"
        :data-index="i"
        @click="choose(link.url)"
        @mousemove="current = i"
      >
        <StudioIcon :name="link.icon" />
        {{ link.label }}
        <span v-if="i === current" aria-hidden="true">↵</span>
      </button>
      <p v-if="!filtered.length" role="status">没有匹配的入口</p>
    </div>
  </el-dialog>
</template>
<script setup lang="ts">
import { computed, onMounted, onBeforeUnmount, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { Search } from '@element-plus/icons-vue'
import type { InputInstance } from 'element-plus'
import StudioIcon, { type StudioSymbol } from './StudioIcon.vue'
type Destination = { url: string; label: string; icon: StudioSymbol }
const props = defineProps<{ links: readonly Destination[] }>()
const router = useRouter()
const route = useRoute()
const shortcut = navigator.platform.includes('Mac') ? '⌘ K' : 'Ctrl K'
const field = ref<InputInstance>()
const opened = ref(false)
const current = ref(0)
const query = ref('')
const destinations: Destination[] = [
  { label: '新建任务', url: '/tasks/new', icon: 'plus' },
  { label: '新建工作流模板', url: '/workflows/new', icon: 'flow' },
]
const filtered = computed(() =>
  [...props.links, ...destinations].filter((x) => (x.label + x.url).includes(query.value.trim().toLowerCase())),
)
// 接管、会话和档案登录页的按键留给远程浏览器。
const canShortcut = computed(() => !['task-detail', 'browsers', 'profile-login'].includes(String(route.name)))
watch(query, () => (current.value = 0))
watch(
  () => route.fullPath,
  () => {
    opened.value = false
  },
)
function show() {
  query.value = ''
  current.value = 0
  opened.value = true
}
function move(delta: number) {
  const count = filtered.value.length
  if (count) {
    current.value = (current.value + delta + count) % count
    document
      .querySelector('.jump-sheet .choices [data-index="' + current.value + '"]')
      ?.scrollIntoView({ block: 'nearest' })
  }
}
function choose(url: string) {
  opened.value = false
  void router.push(url)
}
function chooseCurrent(event: KeyboardEvent) {
  const item = filtered.value[current.value]
  if (!event.isComposing && item) choose(item.url)
}
function onKey(event: KeyboardEvent) {
  if (!(event.ctrlKey || event.metaKey) || event.altKey || event.shiftKey || event.key.toLowerCase() !== 'k')
    return
  if (window.matchMedia('(max-width: 700px)').matches) return
  if (event.defaultPrevented || event.isComposing || !canShortcut.value || opened.value) return
  if (event.target instanceof Element && event.target.closest('input,textarea,select,[contenteditable]')) return
  if (Array.from(document.querySelectorAll('.el-overlay')).some((layer) => layer.getClientRects().length)) return
  event.preventDefault()
  show()
}
onMounted(() => window.addEventListener('keydown', onKey))
onBeforeUnmount(() => window.removeEventListener('keydown', onKey))
</script>
<style scoped>
.quick-launch,
.choices button {
  font: inherit;
  color: var(--muted);
  border: none;
  display: flex;
  gap: 9px;
  align-items: center;
  padding: 0 11px;
  cursor: pointer;
  border-radius: 11px;
}
.quick-launch {
  min-height: 36px;
  margin-top: 18px;
  gap: 8px;
  background: color-mix(in srgb, var(--paper) 78%, transparent);
  font-size: 13px;
  box-shadow: inset 0 0 0 1px var(--line);
  border-radius: 10px;
  padding: 0 10px;
  transition:
    background-color 0.16s ease,
    color 0.16s ease;
}
.quick-launch:hover {
  background: var(--paper);
  color: #2c3a4d;
}
.quick-launch svg {
  width: 16px;
  opacity: 0.8;
}
kbd {
  font: 500 10px var(--el-font-family);
  margin-left: auto;
  padding: 1px 6px;
  border-radius: 6px;
  background: color-mix(in srgb, var(--action-fill) 8%, transparent);
  border: 1px solid transparent;
  color: var(--muted);
  letter-spacing: 0.02em;
}
:global(.sidebar-folded .quick-launch) {
  justify-content: center;
}
:global(.sidebar-folded .quick-launch span),
:global(.sidebar-folded .quick-launch kbd) {
  display: none;
}
.choices {
  margin-top: 14px;
  display: grid;
  gap: 3px;
  max-height: max(124px, calc(75dvh - 138px));
  overflow: auto;
}
.choices button {
  color: var(--ink);
  background: transparent;
  height: 40px;
  border-radius: 10px;
}
.choices .highlight {
  background: var(--action-soft);
  color: var(--action-text);
}
.choices span {
  margin-left: auto;
}
@media (max-height: 690px) {
  .quick-launch {
    margin-top: 10px;
  }
}
</style>
