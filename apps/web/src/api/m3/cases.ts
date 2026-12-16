import { request } from '@/api/client'
import type { CaseList } from '@contracts/types'

/**
 * 案例库：GET /api/cases。
 * 返回项目可见的 enabled 案例（含 goalTemplate 与 params 定义）。
 */
export function listCases(signal?: AbortSignal): Promise<CaseList> {
  return request<CaseList>('/cases', { signal })
}
