import { request } from '@/api/client'
import type {
  ActRequest,
  ActResult,
  CreateProfileRequest,
  EvalReport,
  EvalRun,
  EvalRunList,
  EvalRunRequest,
  EvalTaskResultList,
  LoadProfileRequest,
  Observation,
  ProfileList,
  ProfileMeta,
  SessionResponse,
  SessionStorageState,
  StorageRefResponse,
  UpdateStorageRefRequest,
  VerifyProfileResult,
} from '@contracts/types'

export const listProfiles = () => request<ProfileList>('/profiles')

export const getProfile = (profileId: string) =>
  request<ProfileMeta>(`/profiles/${encodeURIComponent(profileId)}`)

export const createProfile = (body: CreateProfileRequest) =>
  request<ProfileMeta>('/profiles', {
    method: 'POST',
    body: JSON.stringify(body),
  })

export const updateStorageRef = (profileId: string, body: UpdateStorageRefRequest) =>
  request<ProfileMeta>(`/profiles/${encodeURIComponent(profileId)}/storage-ref`, {
    method: 'PUT',
    body: JSON.stringify(body),
  })

export const loadProfile = (body: LoadProfileRequest) =>
  request<StorageRefResponse>('/profiles/load', {
    method: 'POST',
    body: JSON.stringify(body),
  })

export const verifyProfile = (profileId: string) =>
  request<VerifyProfileResult>(`/profiles/${encodeURIComponent(profileId)}/verify`, {
    method: 'POST',
  })

export const getSession = (sessionId: string) =>
  request<SessionResponse>(`/sessions/${encodeURIComponent(sessionId)}`)

export const getSessionObservation = (sessionId: string) =>
  request<Observation>(`/sessions/${encodeURIComponent(sessionId)}/observation`)

export const actSession = (sessionId: string, body: ActRequest) =>
  request<ActResult>(`/sessions/${encodeURIComponent(sessionId)}/act`, {
    method: 'POST',
    body: JSON.stringify(body),
  })

export const exportSessionStorageState = (sessionId: string) =>
  request<SessionStorageState>(`/sessions/${encodeURIComponent(sessionId)}/storage-state`)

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
