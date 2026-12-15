import { request } from '@/api/client'
import type {
  CreateProfileRequest,
  EvalReport,
  EvalRun,
  EvalRunList,
  EvalRunRequest,
  EvalTaskResultList,
  ProfileList,
  ProfileMeta,
} from '@contracts/types'

function headers(projectId: string) {
  return { 'X-Project-Id': projectId }
}

export const listProfiles = (projectId: string) =>
  request<ProfileList>('/profiles', { headers: headers(projectId) })

export const createProfile = (projectId: string, body: CreateProfileRequest) =>
  request<ProfileMeta>('/profiles', {
    method: 'POST',
    headers: headers(projectId),
    body: JSON.stringify(body),
  })

export const deleteProfile = (projectId: string, profileId: string) =>
  request<void>(`/profiles/${encodeURIComponent(profileId)}`, {
    method: 'DELETE',
    headers: headers(projectId),
  })

export const listEvalRuns = (projectId: string) =>
  request<EvalRunList>('/eval/runs', { headers: headers(projectId) })

export const createEvalRun = (projectId: string, body: EvalRunRequest) =>
  request<EvalRun>('/eval/runs', {
    method: 'POST',
    headers: headers(projectId),
    body: JSON.stringify(body),
  })

export const getEvalRun = (projectId: string, runId: string) =>
  request<EvalRun>(`/eval/runs/${encodeURIComponent(runId)}`, {
    headers: headers(projectId),
  })

export const listEvalTasks = (projectId: string, runId: string) =>
  request<EvalTaskResultList>(`/eval/runs/${encodeURIComponent(runId)}/tasks`, {
    headers: headers(projectId),
  })

export const getEvalReport = (projectId: string, runId: string) =>
  request<EvalReport>(`/eval/runs/${encodeURIComponent(runId)}/report`, {
    headers: headers(projectId),
  })

export const cancelEvalRun = (projectId: string, runId: string) =>
  request<EvalRun>(`/eval/runs/${encodeURIComponent(runId)}/cancel`, {
    method: 'POST',
    headers: headers(projectId),
  })
