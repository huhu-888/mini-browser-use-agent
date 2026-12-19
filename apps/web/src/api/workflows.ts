import type {
  ProfileList,
  RunWorkflowRequest,
  RunWorkflowResponse,
  Workflow,
  WorkflowList,
  WorkflowRunList,
  WorkflowUpsertRequest,
} from '@contracts/types'
import { request } from './client'

/**
 * M5 工作流的 HTTP 封装。
 *
 * JWT 与 X-Project-Id 由 `client.request` 从统一会话（`api/session`）自动注入，
 * 这里只拼路径和请求体——不要自己读 localStorage，否则会和 M1/M4 的会话真源分叉。
 */
export function listWorkflows(page = 0, size = 20): Promise<WorkflowList> {
  return request<WorkflowList>(`/workflows?page=${page}&size=${size}`)
}

export function getWorkflow(id: string): Promise<Workflow> {
  return request<Workflow>(`/workflows/${id}`)
}

export function createWorkflow(body: WorkflowUpsertRequest): Promise<Workflow> {
  return request<Workflow>('/workflows', {
    method: 'POST',
    body: JSON.stringify(body),
  })
}

export function updateWorkflow(id: string, body: WorkflowUpsertRequest): Promise<Workflow> {
  return request<Workflow>(`/workflows/${id}`, {
    method: 'PUT',
    body: JSON.stringify(body),
  })
}

/** 运行一次：渲染与留痕都在服务端做，这里只传参数值。 */
export function runWorkflow(
  id: string,
  body: RunWorkflowRequest,
): Promise<RunWorkflowResponse> {
  return request<RunWorkflowResponse>(`/workflows/${id}/run`, {
    method: 'POST',
    body: JSON.stringify(body),
  })
}

export function listWorkflowRuns(
  id: string,
  page = 0,
  size = 20,
): Promise<WorkflowRunList> {
  return request<WorkflowRunList>(`/workflows/${id}/runs?page=${page}&size=${size}`)
}

/**
 * 读 M6 的 Profile 列表，给编辑页的 Profile 下拉用（M5 只取 id + 当前版本，不碰登录态）。
 *
 * <p>放在这里而不是复用 `views/M6/api`：那个函数要求显式传 projectId，而 M5 页面
 * 依赖 `client.request` 从会话注入，两边签名对不上；这里只是只读引用，不写 M6 的数据。
 */
export function listProfiles(): Promise<ProfileList> {
  return request<ProfileList>('/profiles')
}
