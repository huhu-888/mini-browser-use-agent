import { getProjectId, getToken } from '@/api/session'
import { handleUnauthorized } from '@/api/authRecovery'
import { API_BASE, ApiError, isAbortError, parseProblem, request } from './http'
import type { RunArtifact, RunArtifactPage } from '@contracts/types'
export type RunArtifactKind = 'SCREENSHOT' | 'VIDEO'
export interface ArtifactListQuery { kind?: RunArtifactKind; afterSeq?: number; limit?: number }
export function listRunArtifacts(runId: string, query: ArtifactListQuery = {}, signal?: AbortSignal): Promise<RunArtifactPage> {
  const qs = new URLSearchParams()
  if (query.kind) qs.set('kind', query.kind)
  qs.set('afterSeq', String(query.afterSeq ?? 0))
  qs.set('limit', String(query.limit ?? 100))
  return request<RunArtifactPage>(`/runs/${encodeURIComponent(runId)}/artifacts?${qs.toString()}`, { signal })
}
export async function readScreenshots(id: string, signal: AbortSignal, options: { key?: string, preview?: boolean } = {}) {
  const images: RunArtifact[] = [], seen = new Set<number>()
  let afterSeq = 0, maxSeq = 0
  for (let i = 0; i < (options.key ? 20 : 30) && !signal.aborted; i++) {
    const page = await listRunArtifacts(id, { kind: 'SCREENSHOT', afterSeq, limit: 100 }, signal)
    if (signal.aborted || !Array.isArray(page?.items) || !page.items.length) break
    for (const image of page.items) {
      if (!image) continue
      if (options.key) {
        if (image.artifactKey === options.key) return [image]
        continue
      }
      if (options.preview ? image.kind !== 'SCREENSHOT' : seen.has(image.seq)) continue
      seen.add(image.seq)
      images.push(image)
      maxSeq = Math.max(maxSeq, image.seq)
    }
    if (!page.hasMore) break
    const cursor = page.nextAfterSeq, next = options.preview ? cursor ?? maxSeq
      : typeof cursor === 'number' && cursor > afterSeq ? cursor : page.items.at(-1)?.seq ?? afterSeq
    if (next <= afterSeq) break
    afterSeq = next
  }
  return images.sort((a, b) => a.seq - b.seq)
}
function resolveContentUrl(contentPath: string): string {
  const p = contentPath.trim()
  if (/^https?:\/\//i.test(p)) return p
  if (p.startsWith(`${API_BASE}/`)) return p
  return `${API_BASE}${p.startsWith('/') ? '' : '/'}${p}`
}
export async function fetchArtifactBlob(contentPath: string, signal?: AbortSignal): Promise<Blob> {
  if (!contentPath || !contentPath.trim()) throw new Error('缺少产物地址')
  const headers = new Headers(), token = getToken()
  if (token) {
    headers.set('Authorization', `Bearer ${token}`)
  }
  const projectId = (getProjectId() ?? '').trim()
  if (projectId) headers.set('X-Project-Id', projectId)
  const res = await fetch(resolveContentUrl(contentPath), { method: 'GET', headers, signal, redirect: 'follow', credentials: 'omit' })
  if (!res.ok) {
    let rawBody = ''
    try { rawBody = await res.text() } catch (err) { if (isAbortError(err)) throw err }
    // 证据帧/产物取图同样携带登录 JWT，401 走统一恢复（避免只报错不引导重新登录）。
    if (res.status === 401) { await handleUnauthorized(token ?? null) }
    throw new ApiError(res.status, rawBody, parseProblem(rawBody, res.status))
  }
  return res.blob()
}
