import { computed } from 'vue'
import { authState, currentProjectName } from '@/stores/auth'

/**
 * M3 所有页面共享的「当前项目」上下文。
 * X-Project-Id 由 api/client 自动注入；这里只读，不提供项目切换（顶部 ProjectSwitcher 负责，
 * 切换后 App.vue 会按新 projectId 重建当前页面）。
 */
export function useProject() {
  const projectId = computed(() => authState.projectId)
  const projectName = computed(() => currentProjectName.value)
  const hasProject = computed(() => projectId.value.trim().length > 0)
  return { projectId, projectName, hasProject }
}
