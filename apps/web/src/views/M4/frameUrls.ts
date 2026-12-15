import type { RecordingFramesPage } from '@contracts/types'
import type { RecordingManifestFrame } from './timeline'

export interface FrameWindowResult {
  loadedCount: number
  warnings: string[]
}

type FramesPageFetcher = (
  sessionId: string,
  afterOffsetMs: number,
  limit: number,
) => Promise<RecordingFramesPage>

/**
 * 关键帧 URL 的邻域缓存。
 *
 * <p>时间轴由 manifest 提供；这里只向 C2 请求当前帧附近的 URL 窗口，
 * 不扫描整条录像。URL 只按 frameKey 保存在内存，过期时删除对应邻域后再取。
 */
export class RecordingFrameUrlStore {
  private readonly urls = new Map<string, string>()
  private readonly inflight = new Map<string, Promise<FrameWindowResult>>()
  private readonly fetcher: FramesPageFetcher
  private generation = 0

  constructor(fetcher: FramesPageFetcher) {
    this.fetcher = fetcher
  }

  clear(): void {
    this.generation++
    this.urls.clear()
    this.inflight.clear()
  }

  snapshot(): Record<string, string> {
    return Object.fromEntries(this.urls)
  }

  ensureAround(
    sessionId: string,
    manifestFrames: readonly RecordingManifestFrame[],
    centerIndex: number,
    radius = 6,
  ): Promise<FrameWindowResult> {
    if (manifestFrames.length === 0 || centerIndex < 0 || centerIndex >= manifestFrames.length) {
      return Promise.resolve({ loadedCount: 0, warnings: [] })
    }

    const startIndex = Math.max(0, centerIndex - radius)
    const endIndex = Math.min(manifestFrames.length - 1, centerIndex + radius)
    const needed = manifestFrames.slice(startIndex, endIndex + 1)
    if (needed.every(frame => this.urls.has(frame.frameKey))) {
      return Promise.resolve({ loadedCount: 0, warnings: [] })
    }

    const afterOffsetMs = startIndex === 0
      ? -1
      : manifestFrames[startIndex - 1].offsetMs
    const limit = Math.min(500, Math.max(20, endIndex - startIndex + 1))
    const requestKey = `${sessionId}:${afterOffsetMs}:${limit}`
    const existing = this.inflight.get(requestKey)
    if (existing) {
      return existing
    }

    const generation = this.generation
    const pending = this.fetchWindow(
      sessionId,
      manifestFrames,
      afterOffsetMs,
      limit,
      needed,
      generation,
    ).finally(() => {
      if (this.inflight.get(requestKey) === pending) {
        this.inflight.delete(requestKey)
      }
    })
    this.inflight.set(requestKey, pending)
    return pending
  }

  invalidateAround(
    manifestFrames: readonly RecordingManifestFrame[],
    centerIndex: number,
    radius = 6,
  ): void {
    if (centerIndex < 0 || centerIndex >= manifestFrames.length) {
      return
    }
    // 让已经发出但尚未返回的旧窗口失效，防止旧 URL 在换址后又被写回。
    this.generation++
    this.inflight.clear()
    const startIndex = Math.max(0, centerIndex - radius)
    const endIndex = Math.min(manifestFrames.length - 1, centerIndex + radius)
    for (const frame of manifestFrames.slice(startIndex, endIndex + 1)) {
      this.urls.delete(frame.frameKey)
    }
  }

  private async fetchWindow(
    sessionId: string,
    manifestFrames: readonly RecordingManifestFrame[],
    afterOffsetMs: number,
    limit: number,
    needed: readonly RecordingManifestFrame[],
    generation: number,
  ): Promise<FrameWindowResult> {
    const page = await this.fetcher(sessionId, afterOffsetMs, limit)
    if (generation !== this.generation) {
      return { loadedCount: 0, warnings: [] }
    }
    const warnings: string[] = []
    let loadedCount = 0

    for (const frame of page.items) {
      const manifestFrame = manifestFrames.find(candidate =>
        candidate.offsetMs === frame.offsetMs && candidate.frameKey === frame.frameKey)
      if (!manifestFrame) {
        warnings.push(`C2 返回了 manifest 中不存在或错配的帧：${frame.frameKey}`)
        continue
      }
      if (!frame.url || !frame.url.trim()) {
        warnings.push(`关键帧缺少预签名地址：${frame.frameKey}`)
        continue
      }
      this.urls.set(frame.frameKey, frame.url)
      loadedCount++
    }

    const missing = needed.filter(frame => !this.urls.has(frame.frameKey))
    if (missing.length > 0) {
      warnings.push(`当前邻域仍有 ${missing.length} 帧未取得 URL`)
    }
    return { loadedCount, warnings }
  }
}
