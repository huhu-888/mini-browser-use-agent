import { computed } from 'vue'
import { getProjectId } from '@/api/session'

/**
 * M3 所有页面共享的「当前项目」上下文。
 * X-Project-Id 由 @/api/m3/http 从统一会话读取并自动注入；这里只读。
 * 项目选择/切换由 M1 写入 @/api/session 的 mb.projectId。
 */
export function useProject() {
  const projectId = computed(() => getProjectId() ?? '')
  const projectName = computed(() => projectId.value || '未选择项目')
  const hasProject = computed(() => projectId.value.trim().length > 0)
  return { projectId, projectName, hasProject }
}
