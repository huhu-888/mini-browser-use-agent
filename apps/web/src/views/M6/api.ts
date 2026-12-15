import { request } from '@/api/client'
import type { CreateProfileRequest, ProfileList, ProfileMeta } from '@contracts/types'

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
