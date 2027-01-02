import type { ProfileMeta } from '@contracts/types'
import type { TagType } from './presentation'
export type ProfileMode = 'none' | 'select' | 'manual'
export interface ProfileChoice { mode: ProfileMode; profileId: string; profileVersion: number | null }
export interface ProfileErrors { profileId?: string; profileVersion?: string; form?: string }
export interface ProfileOption { key: string; label: string; profileId: string; version: number; status: ProfileMeta['status'];
  disabled: boolean; reason: string }
export interface ProfileSelectionPayload { profileId: string; profileVersion: number }
export const PROFILE_ID_PATTERN = /^prof_[A-Za-z0-9_]+$/
export const PROFILE_ID_MAX = 64
export const PROFILE_STATUS_TEXT: Record<ProfileMeta['status'], string> = {
  VALID: '有效', UNVERIFIED: '未验证', EXPIRED: '已过期', LOGGED_OUT: '登录态失效' }
export function profileStatusText(status: ProfileMeta['status'] | undefined | null): string {
  return !status ? '未知' : PROFILE_STATUS_TEXT[status] ?? status
}
export function profileStatusTagType(status: ProfileMeta['status'] | undefined | null): TagType {
  switch (status) {
    case 'VALID': return 'success'
    case 'UNVERIFIED': return 'warning'
    case 'EXPIRED':
    case 'LOGGED_OUT': return 'danger'
    default: return 'info'
  }
}
export function emptyProfileChoice(): ProfileChoice { return { mode: 'none', profileId: '', profileVersion: null } }
// 只允许状态为 VALID 的「当前版本」被选择：未验证 / 已过期 / 登录失效的 Profile 需先到 Profile 页处理，不能直接用于新 run。
export function buildProfileOptions(items: ProfileMeta[]): ProfileOption[] {
  const list = Array.isArray(items) ? items : []
  return list.filter((p) => p && typeof p.profileId === 'string' && typeof p.currentVersion === 'number').map((p) => {
      const disabled = p.status !== 'VALID', statusText = profileStatusText(p.status)
      const site = p.site ? `（${p.site}）` : ''
      return {
        key: `${p.profileId}@${p.currentVersion}`,
        label: `${p.name || p.profileId}${site} · v${p.currentVersion} · ${statusText}${disabled ? '（不可选）' : ''}`,
        profileId: p.profileId, version: p.currentVersion, status: p.status, disabled,
        reason: disabled ? `当前版本状态为「${statusText}」，请先在 Profile 页处理后再选` : '' }
    })
}
export function findProfile(items: ProfileMeta[], profileId: string): ProfileMeta | undefined {
  return items.find((p) => p.profileId === profileId)
}
export function profileRefOf(profileId: string | null | undefined, profileVersion: number | null | undefined): string {
  if (!profileId) return '未使用 Profile（匿名）'
  return profileVersion === null || profileVersion === undefined ? profileId : `${profileId} · v${profileVersion}`
}
// 校验 Profile 选择。
export function validateProfileSelection(choice: ProfileChoice, items?: ProfileMeta[] | null): ProfileErrors {
  const errors: ProfileErrors = {}
  if (choice.mode === 'none') return errors
  const id = (choice.profileId ?? '').trim()
  if (!id) { errors.profileId = '请填写 Profile ID' } else if (id.length > PROFILE_ID_MAX) {
    errors.profileId = `Profile ID 不能超过 ${PROFILE_ID_MAX} 个字符`
  } else if (!PROFILE_ID_PATTERN.test(id)) { errors.profileId = 'Profile ID 格式应为 prof_ 开头的字母、数字或下划线' }
  const version = choice.profileVersion
  if (version == null || Number.isNaN(version)) errors.profileVersion = '请填写 Profile 版本号'
  else if (!Number.isInteger(version) || version < 1) errors.profileVersion = '版本号必须是 ≥ 1 的整数'
  if (!errors.profileId && !errors.profileVersion && choice.mode === 'select' && items) {
    const found = items.find((p) => p.profileId === id)
    if (!found) { errors.profileId = '该 Profile 已不在当前项目列表中，请重新选择' } else if (found.currentVersion !== version) {
      errors.profileVersion = `该 Profile 当前版本为 v${found.currentVersion}，请重新选择`
    } else if (found.status !== 'VALID') {
      errors.form = `当前版本状态为「${profileStatusText(found.status)}」，不可用于新任务，请先在 Profile 页处理后再选`
    }
  }
  return errors
}
// 校验通过后转为请求字段；mode=none 返回 null（不携带 Profile 字段）。
export function buildProfilePayload(choice: ProfileChoice, items?: ProfileMeta[] | null): ProfileSelectionPayload | null {
  if (choice.mode === 'none') return null
  const errors = validateProfileSelection(choice, items)
  if (Object.keys(errors).length > 0) return null
  if (choice.profileVersion === null) return null
  return { profileId: choice.profileId.trim(), profileVersion: choice.profileVersion }
}
export interface ProfilePrefillResolution {
  choice: ProfileChoice
  // Profile 列表尚未加载完成：当前先按原 Profile 预填，加载完成后再校正。
  pending: boolean
  // 需要展示给用户的回退提示（原 Profile 失效/参数不合法）；空串表示无需提示。
  notice: string
}
const NO_PROFILE_NOTICE = ''
export function resolveProfilePrefill(profileIdRaw: string | number | null | undefined,
  profileVersionRaw: string | number | null | undefined, items?: ProfileMeta[] | null): ProfilePrefillResolution {
  const id = String(profileIdRaw ?? '').trim(), versionText = String(profileVersionRaw ?? '').trim()
  const anonymous = (notice = '') => ({ choice: emptyProfileChoice(), pending: false, notice })
  if (!id && !versionText) return anonymous()
  const version = Number(versionText)
  if (!id || id.length > PROFILE_ID_MAX || !PROFILE_ID_PATTERN.test(id) || !Number.isInteger(version) || version < 1) {
    const label = `${id || '（缺少 Profile ID）'} · ${versionText ? 'v' + versionText : '（缺少版本）'}`
    return anonymous(`原任务携带的 Profile 参数（${label}）不完整或格式不合法，已回退为匿名模式，请按需重新选择。`)
  }
  const prefill: ProfileChoice = { mode: 'select', profileId: id, profileVersion: version }
  if (!items) return { choice: prefill, pending: true, notice: NO_PROFILE_NOTICE }
  const found = findProfile(items, id), label = `原任务使用的 Profile（${id} · v${version}）`
  if (!found) return anonymous(`${label}已不在当前项目列表中，已回退为匿名模式，请按需重新选择。`)
  if (found.currentVersion !== version)
    return anonymous(`${label}当前版本已变为 v${found.currentVersion}，旧版本不可再选，已回退为匿名模式，请重新选择。`)
  if (found.status !== 'VALID')
    return anonymous(`${label}当前状态为「${profileStatusText(found.status)}」，不可用于新任务，已回退为匿名模式；请先到 Profile 页处理后再选。`)
  return { choice: prefill, pending: false, notice: NO_PROFILE_NOTICE }
}
