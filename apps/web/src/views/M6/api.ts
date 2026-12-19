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

export const listProfiles = () => request<ProfileList>('/profiles')

export const createProfile = (body: CreateProfileRequest) =>
  request<ProfileMeta>('/profiles', {
    method: 'POST',
    body: JSON.stringify(body),
  })

export const deleteProfile = (profileId: string) =>
  request<void>(`/profiles/${encodeURIComponent(profileId)}`, {
    method: 'DELETE',
  })

export const listEvalRuns = () => request<EvalRunList>('/eval/runs')

export const createEvalRun = (body: EvalRunRequest) =>
  request<EvalRun>('/eval/runs', {
    method: 'POST',
    body: JSON.stringify(body),
  })

export const getEvalRun = (runId: string) =>
  request<EvalRun>(`/eval/runs/${encodeURIComponent(runId)}`, {
  })

export const listEvalTasks = (runId: string) =>
  request<EvalTaskResultList>(`/eval/runs/${encodeURIComponent(runId)}/tasks`, {
  })

export const getEvalReport = (runId: string) =>
  request<EvalReport>(`/eval/runs/${encodeURIComponent(runId)}/report`, {
  })

export const cancelEvalRun = (runId: string) =>
  request<EvalRun>(`/eval/runs/${encodeURIComponent(runId)}/cancel`, {
    method: 'POST',
  })
