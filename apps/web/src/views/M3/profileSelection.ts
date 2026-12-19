import type { ProfileMeta } from '@contracts/types'
import type { TagType } from './presentation'

export type ProfileMode = 'none' | 'select' | 'manual'

export interface ProfileChoice {
  mode: ProfileMode
  profileId: string
  profileVersion: number | null
}

export interface ProfileErrors {
  profileId?: string
  profileVersion?: string
  form?: string
}

export interface ProfileOption {
  /** 下拉选项唯一键：profileId@version */
  key: string
  label: string
  profileId: string
  version: number
  status: ProfileMeta['status']
  disabled: boolean
  reason: string
}

export interface ProfileSelectionPayload {
  profileId: string
  profileVersion: number
}

/** 与 RunTaskRequest.profileId 的 pattern 保持一致。 */
export const PROFILE_ID_PATTERN = /^prof_[A-Za-z0-9_]+$/
export const PROFILE_ID_MAX = 64

export const PROFILE_STATUS_TEXT: Record<ProfileMeta['status'], string> = {
  VALID: '有效',
  UNVERIFIED: '未验证',
  EXPIRED: '已过期',
  LOGGED_OUT: '登录态失效',
}

export function profileStatusText(status: ProfileMeta['status'] | undefined | null): string {
  if (!status) return '未知'
  return PROFILE_STATUS_TEXT[status] ?? status
}

export function profileStatusTagType(status: ProfileMeta['status'] | undefined | null): TagType {
  switch (status) {
    case 'VALID':
      return 'success'
    case 'UNVERIFIED':
      return 'warning'
    case 'EXPIRED':
    case 'LOGGED_OUT':
      return 'danger'
    default:
      return 'info'
  }
}

export function emptyProfileChoice(): ProfileChoice {
  return { mode: 'none', profileId: '', profileVersion: null }
}

/**
 * 把 GET /profiles 的结果转成下拉选项。只允许状态为 VALID 的「当前版本」被选择：
 * 未验证 / 已过期 / 登录失效的 Profile 需先到 Profile 页处理，不能直接用于新 run。
 */
export function buildProfileOptions(items: ProfileMeta[]): ProfileOption[] {
  const list = Array.isArray(items) ? items : []
  return list
    .filter((p) => p && typeof p.profileId === 'string' && typeof p.currentVersion === 'number')
    .map((p) => {
      const disabled = p.status !== 'VALID'
      const statusText = profileStatusText(p.status)
      const site = p.site ? `（${p.site}）` : ''
      return {
        key: `${p.profileId}@${p.currentVersion}`,
        label: `${p.name || p.profileId}${site} · v${p.currentVersion} · ${statusText}${disabled ? '（不可选）' : ''}`,
        profileId: p.profileId,
        version: p.currentVersion,
        status: p.status,
        disabled,
        reason: disabled ? `当前版本状态为「${statusText}」，请先在 Profile 页处理后再选` : '',
      }
    })
}

export function findProfile(items: ProfileMeta[], profileId: string): ProfileMeta | undefined {
  return items.find((p) => p.profileId === profileId)
}

export function profileRefOf(profileId: string | null | undefined, profileVersion: number | null | undefined): string {
  if (!profileId) return '未使用 Profile（匿名）'
  return profileVersion === null || profileVersion === undefined ? profileId : `${profileId} · v${profileVersion}`
}

/**
 * 校验 Profile 选择。`items` 传当前已加载的列表用于 select 模式交叉校验；
 * 列表尚未加载/加载失败时传 null，跳过交叉校验（ID/版本号格式仍会校验，其余交给后端错误码）。
 */
export function validateProfileSelection(choice: ProfileChoice, items?: ProfileMeta[] | null): ProfileErrors {
  const errors: ProfileErrors = {}
  if (choice.mode === 'none') return errors

  const id = (choice.profileId ?? '').trim()
  if (!id) {
    errors.profileId = '请填写 Profile ID'
  } else if (id.length > PROFILE_ID_MAX) {
    errors.profileId = `Profile ID 不能超过 ${PROFILE_ID_MAX} 个字符`
  } else if (!PROFILE_ID_PATTERN.test(id)) {
    errors.profileId = 'Profile ID 格式应为 prof_ 开头的字母、数字或下划线'
  }

  const version = choice.profileVersion
  if (version === null || version === undefined || Number.isNaN(version)) {
    errors.profileVersion = '请填写 Profile 版本号'
  } else if (!Number.isInteger(version) || version < 1) {
    errors.profileVersion = '版本号必须是 ≥ 1 的整数'
  }

  if (!errors.profileId && !errors.profileVersion && choice.mode === 'select' && items) {
    const found = items.find((p) => p.profileId === id)
    if (!found) {
      errors.profileId = '该 Profile 已不在当前项目列表中，请重新选择'
    } else if (found.currentVersion !== version) {
      errors.profileVersion = `该 Profile 当前版本为 v${found.currentVersion}，请重新选择`
    } else if (found.status !== 'VALID') {
      errors.form = `当前版本状态为「${profileStatusText(found.status)}」，不可用于新任务，请先在 Profile 页处理后再选`
    }
  }
  return errors
}

/** 校验通过后转为请求字段；mode=none 返回 null（不携带 Profile 字段）。 */
export function buildProfilePayload(choice: ProfileChoice, items?: ProfileMeta[] | null): ProfileSelectionPayload | null {
  if (choice.mode === 'none') return null
  const errors = validateProfileSelection(choice, items)
  if (Object.keys(errors).length > 0) return null
  if (choice.profileVersion === null) return null
  return { profileId: choice.profileId.trim(), profileVersion: choice.profileVersion }
}
