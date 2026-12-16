import { API_BASE, ApiError, isAbortError, isAuthExpired, parseProblem, readAuthSession, request } from '@/api/client'
import type { RunArtifactPage } from '@contracts/types'

export type RunArtifactKind = 'SCREENSHOT' | 'VIDEO'

export interface ArtifactListQuery {
  kind?: RunArtifactKind
  afterSeq?: number
  limit?: number
}

/** 产物清单：GET /api/runs/{runId}/artifacts?kind&afterSeq&limit（artifactKey 与事件 screenshotKey 同源同值）。 */
export function listRunArtifacts(
  runId: string,
  query: ArtifactListQuery = {},
  signal?: AbortSignal,
): Promise<RunArtifactPage> {
  const qs = new URLSearchParams()
  if (query.kind) qs.set('kind', query.kind)
  qs.set('afterSeq', String(query.afterSeq ?? 0))
  qs.set('limit', String(query.limit ?? 100))
  return request<RunArtifactPage>(`/runs/${encodeURIComponent(runId)}/artifacts?${qs.toString()}`, { signal })
}

function resolveContentUrl(contentPath: string): string {
  const p = contentPath.trim()
  if (/^https?:\/\//i.test(p)) return p
  if (p.startsWith(`${API_BASE}/`)) return p
  return `${API_BASE}${p.startsWith('/') ? '' : '/'}${p}`
}

/**
 * 证据帧取图：GET /api/runs/{runId}/artifacts/content?seq=N（302 到预签名地址，永久有效但需要 JWT）。
 *
 * 为什么这里不走 request()：client.request 固定 `res.text()` + JSON.parse，不能返回二进制；
 * 而 `<img src>` 无法携带 Authorization 头（契约明确要求 fetch + blob）。所以这是 api 层
 * 唯一直接调用 fetch 的地方：复用 readAuthSession / isAuthExpired / parseProblem，错误仍抛 ApiError。
 * 302 由浏览器自动跟随（redirect: 'follow'）。
 */
export async function fetchArtifactBlob(contentPath: string, signal?: AbortSignal): Promise<Blob> {
  if (!contentPath || !contentPath.trim()) {
    throw new Error('缺少产物地址')
  }
  const headers = new Headers()
  const session = readAuthSession()
  if (session && session.token && !isAuthExpired(session)) {
    headers.set('Authorization', `Bearer ${session.token}`)
  }
  const projectId = (session?.projectId ?? '').trim()
  if (projectId) headers.set('X-Project-Id', projectId)

  const res = await fetch(resolveContentUrl(contentPath), {
    method: 'GET',
    headers,
    signal,
    redirect: 'follow',
    credentials: 'omit',
  })
  if (!res.ok) {
    let rawBody = ''
    try {
      rawBody = await res.text()
    } catch (err) {
      if (isAbortError(err)) throw err
    }
    throw new ApiError(res.status, rawBody, parseProblem(rawBody, res.status))
  }
  return res.blob()
}
