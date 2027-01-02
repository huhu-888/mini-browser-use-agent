import { computed } from 'vue'
import { getProjectId } from '@/api/session'
// X-Project-Id 由 @/api/m3/http 从统一会话读取并自动注入；这里只读。
export function useProject() {
  const projectId = computed(() => getProjectId() ?? '')
  const projectName = computed(() => projectId.value || '未选择项目')
  const hasProject = computed(() => projectId.value.trim().length > 0)
  return { projectId, projectName, hasProject }
}
