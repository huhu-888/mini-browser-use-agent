<template>
  <div class="m2-sessions">
    <!-- 返回条放在容器里而不是画面页内部：LiveView 是纯观看组件，
         它不该知道自己被谁挂载、也不该负责导航。 -->
    <div v-if="viewing" class="back-bar">
      <el-button link type="primary" @click="backToList">← 返回会话列表</el-button>
      <span class="back-sub">
        正在观看 <span class="mono">{{ shortId }}</span>
      </span>
    </div>

    <BrowserListView v-if="!viewing" />
    <!-- 用 v-if 而不是 v-show：离开画面页必须销毁组件，才能触发 LiveView 的
         onBeforeUnmount 去断开 WS 并清掉重连定时器。藏起来的话通道一直挂着。 -->
    <LiveView v-else />
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import BrowserListView from './BrowserListView.vue'
import LiveView from './LiveView.vue'

/**
 * /browsers 的容器：列表 ⇄ 画面。
 *
 * 路径保持 /browsers 不变（详细设计 §7：路由与 meta.module 不动，只换 component）。
 * 用 URL 上的 `?sessionId=` 作为"当前在看哪个会话"的唯一真源，而不是组件内部状态：
 * 刷新页面、从列表页复制链接给同事、浏览器后退，三种情况行为一致。
 */
const route = useRoute()
const router = useRouter()

const viewing = computed(() => String(route.query.sessionId ?? '').trim() !== '')

const shortId = computed(() => String(route.query.sessionId ?? '').slice(0, 8))

function backToList(): void {
  void router.push({ path: '/browsers' })
}
</script>

<style scoped>
.m2-sessions {
  padding: 4px 2px;
}

.back-bar {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 8px;
}

.back-sub {
  color: #909399;
  font-size: 12px;
}

.mono {
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  color: #606266;
}
</style>
