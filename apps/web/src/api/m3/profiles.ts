import type { ProfileList } from '@contracts/types'
import { request } from './http'
export function listProfiles(): Promise<ProfileList> { return request<ProfileList>('/profiles') }
