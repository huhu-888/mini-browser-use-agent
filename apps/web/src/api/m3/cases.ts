import { request } from './http'
import type { CaseList } from '@contracts/types'
export function listCases(signal?: AbortSignal): Promise<CaseList> { return request<CaseList>('/cases', { signal }) }
