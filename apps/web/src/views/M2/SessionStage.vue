<template>
  <el-card shadow="never" class="session-stage">
    <div class="stage-bar">
      <el-tag size="small" :type="connTagType">{{ connLabel }}</el-tag>
      <span class="stage-bar-sub">{{ sessionStatus || '—' }}</span>
      <span class="spacer" />
      <!-- 连接 / 断开放在这里，不放到宿主页面里：断开是一次真动作（要 close socket、
           作废还在换票的那次请求、清重连定时器），只有拥有 socket 的这一层能安全地做。
           宿主想控制就连 `autoConnect`，别去够组件实例。 -->
      <template v-if="showConnect">
        <el-button v-if="!isOpen" size="small" type="primary" :loading="isConnecting" @click="connect()">
          连接
        </el-button>
        <el-button v-else size="small" @click="disconnect">断开</el-button>
      </template>
      <template v-if="showControl && isOpen">
        <!-- 没有这块就没法验证键鼠：新建会话的 control.holder 是 AGENT（SessionService:1141），
             而服务端 applyInput 硬校验 holder 必须是 HUMAN，不接管发什么都是 409。 -->
        <el-button
          v-if="control.holder === 'AGENT'"
          type="warning"
          size="small"
          :loading="controlBusy"
          @click="takeControl"
        >
          接管控制
        </el-button>
        <el-button v-else size="small" :loading="controlBusy" @click="releaseControl">
          交还控制
        </el-button>
      </template>
    </div>

    <el-alert v-if="errorText" :title="errorText" type="error" show-icon :closable="false" class="stage-alert" />
    <el-alert v-if="notice" :title="notice" type="warning" show-icon :closable="false" class="stage-alert" />
    <el-alert v-if="inputNotice" :title="inputNotice" type="info" show-icon :closable="false" class="stage-alert" />

    <div class="stage">
      <canvas
        ref="canvasRef"
        class="stage-canvas"
        :class="{ 'is-interactive': inputEnabled }"
        :width="viewport.width"
        :height="viewport.height"
      />
      <!-- 键盘与输入法的接收器。canvas 自己收不到中文输入法的组字结果，必须有一个
           可聚焦的表单元素；做成 1px 透明而不是 display:none——后者拿不到焦点，
           输入法的候选框也没有定位锚点。 -->
      <input
        ref="textSinkRef"
        class="text-sink"
        type="text"
        autocomplete="off"
        autocapitalize="off"
        spellcheck="false"
        @focus="keyboardFocused = true"
        @blur="keyboardFocused = false"
      />
      <div v-if="!hasFrame" class="stage-empty">{{ stageHint }}</div>
      <div v-else-if="stageFocusHint" class="stage-focus-hint">{{ stageFocusHint }}</div>
    </div>

    <div v-if="showMeta" class="meta">
      <span>会话状态 <b>{{ sessionStatus || '—' }}</b></span>
      <span>控制方 <b>{{ control.holder }} v{{ control.version }}</b></span>
      <span>输入 <b>{{ inputLabel }}</b></span>
      <span>帧率 <b>{{ fps || '—' }}{{ fps ? ' fps' : '' }}</b></span>
      <span>frameId <b>{{ lastFrameId ?? '—' }}</b></span>
      <span>帧延迟 <b>{{ frameLatencyMs === null ? '—' : frameLatencyMs + ' ms' }}</b></span>
      <span>时钟偏移 <b>{{ clockOffsetMs }} ms</b></span>
      <span>已连接 <b>{{ connectedSeconds }}s</b></span>
      <span>最近一帧 <b>{{ sinceFrameSeconds === null ? '—' : sinceFrameSeconds + 's 前' }}</b></span>
      <span v-if="dialogInfo">页面弹窗 <b>{{ dialogInfo.kind || 'unknown' }}</b></span>
    </div>

    <p v-if="showTip" class="tip">
      画面是 <b>CDP 帧流</b>，渲染完才回 ack；键鼠走 <b>WS 上行 <code>input</code> 帧</b>
      （<code>POST /act</code> 是给 AI 的结构化动作，不是这条路）。点画面即聚焦，
      左/中/右键、滚轮、键盘、中文输入都会发到远端。控制方是 AGENT 时点击不生效，
      先用上面的「接管控制」。
    </p>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted } from 'vue'
import { getProjectId } from '@/api/session'
import { useSessionSocket } from './useSessionSocket'

/**
 * 云浏览器实时画面组件：给一个 sessionId，出画面、能接管、能键鼠操作。
 *
 * **只接 prop，不读路由**。这是它能被 M3 任务详情页内嵌的前提：早先的实现里
 * `useRoute()` 写死在组件内，`?sessionId=` 是唯一入口，M3 想让任务详情页显示
 * 「这个任务正在跑的浏览器」就只能上 iframe——iframe 拿不到父页面的 Vue 状态，
 * 也没法在两块画面之间共享控制权版本号。
 *
 * 现在两个页面共用同一个组件、同一份 WS 协议实现：
 *   - M2 画面页：`/browsers?sessionId=xxx` → `<SessionStage :session-id="..." :auto-connect="false" />`
 *   - M3 任务详情：`/tasks/:id` → `<SessionStage :session-id="run.sessionId" />`
 *
 * `autoConnect` 默认为 true：内嵌场景拿到 id 就该连上；M2 画面页要等人点「连接」
 * （它有一个手输会话 ID 的演示入口），所以那边显式传 false。
 */
const props = withDefaults(
  defineProps<{
    /** 要观看的会话 ID */
    sessionId: string
    /** 项目 ID。不传则从统一会话里取（登录后由 M1 写入） */
    projectId?: string
    /** 挂载后自动连接（默认可直接用）。切会话时也会自动重连 */
    autoConnect?: boolean
    /** 是否显示「接管控制 / 交还控制」按钮。纯旁观场景可以关掉 */
    showControl?: boolean
    /** 是否显示「连接 / 断开」按钮。内嵌场景交给 autoConnect 管，可以关掉 */
    showConnect?: boolean
    /** 是否显示底部状态指标（帧率、帧延迟、帧 id 等） */
    showMeta?: boolean
    /** 是否显示底部说明文案 */
    showTip?: boolean
  }>(),
  {
    projectId: '',
    autoConnect: true,
    showControl: true,
    showConnect: true,
    showMeta: true,
    showTip: true,
  },
)

/** 项目 ID 的取值顺序要摆对：props 显式给的优先，否则用统一会话里的权威值 */
const effectiveProjectId = computed(() => props.projectId.trim() || getProjectId() || '')

const {
  errorText,
  notice,
  inputNotice,
  viewport,
  sessionStatus,
  control,
  fps,
  dialogInfo,
  hasFrame,
  lastFrameId,
  frameLatencyMs,
  clockOffsetMs,
  canvasRef,
  textSinkRef,
  keyboardFocused,
  controlBusy,
  isOpen,
  isConnecting,
  connLabel,
  connTagType,
  stageHint,
  inputEnabled,
  inputLabel,
  stageFocusHint,
  connectedSeconds,
  sinceFrameSeconds,
  connect,
  disconnect,
  attach,
  takeControl,
  releaseControl,
} = useSessionSocket({
  projectId: () => effectiveProjectId.value,
  sessionId: () => props.sessionId,
  autoConnect: props.autoConnect,
})

onMounted(() => {
  attach()
})
</script>

<style scoped>
.session-stage {
  border-radius: 8px;
}

.stage-bar {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-bottom: 8px;
  min-height: 24px;
}

.stage-bar-sub {
  color: #909399;
  font-size: 12px;
}

.spacer {
  flex: 1;
}

.stage-alert {
  margin-bottom: 8px;
}

.stage {
  position: relative;
  background: #1f1f1f;
  border-radius: 6px;
  overflow: hidden;
  min-height: 200px;
  display: flex;
  align-items: center;
  justify-content: center;
}

.stage-canvas {
  display: block;
  /* 宽高都不写死，只给上限，让 canvas 按 1280x720 的原比例自己缩。
     只限宽度是不够的：16:9 的图按容器宽度撑开后，在宽屏上高度会超过一屏，
     把下面的状态栏（帧率 / 帧延迟 / frameId）整个挤到视口外——而那几个数字
     正是挂着看的时候唯一要盯的东西。留 360px 给顶部卡片和状态栏。 */
  max-width: 100%;
  max-height: calc(100vh - 360px);
  width: auto;
  height: auto;
  /* 拖拽时会顺带选中页面文字，选中高亮会盖在画面上，看着像画面出了问题 */
  user-select: none;
  -webkit-user-select: none;
  touch-action: none;
}

.stage-canvas.is-interactive {
  cursor: default;
}

/**
 * 键盘与输入法的接收器。
 *
 * 做成 1px 透明而不是 display:none / visibility:hidden：那两者拿不到焦点，
 * 中文输入法的候选框也没有定位锚点。pointer-events:none 保证它不挡住 canvas 的点击。
 */
.text-sink {
  position: absolute;
  left: 0;
  top: 0;
  width: 1px;
  height: 1px;
  padding: 0;
  border: 0;
  outline: none;
  opacity: 0;
  pointer-events: none;
}

.stage-focus-hint {
  position: absolute;
  left: 50%;
  bottom: 12px;
  transform: translateX(-50%);
  padding: 4px 12px;
  border-radius: 10px;
  background: rgba(0, 0, 0, 0.62);
  color: #fff;
  font-size: 12px;
  pointer-events: none;
  white-space: nowrap;
}

.stage-empty {
  position: absolute;
  inset: 0;
  display: flex;
  align-items: center;
  justify-content: center;
  color: #a8abb2;
  font-size: 13px;
  pointer-events: none;
}

.meta {
  display: flex;
  flex-wrap: wrap;
  gap: 6px 20px;
  margin-top: 12px;
  color: #606266;
  font-size: 12px;
}

.meta b {
  color: #303133;
  font-variant-numeric: tabular-nums;
}

.tip {
  margin: 10px 0 0;
  color: #909399;
  font-size: 12px;
  line-height: 1.7;
}

.tip code {
  background: #f4f4f5;
  padding: 1px 4px;
  border-radius: 3px;
}
</style>
