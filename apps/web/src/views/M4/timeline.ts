import type { Recording } from '@contracts/types'

/** 冻结清单结构。OpenAPI 用 Recording.description 描述它，尚未生成独立 TS schema。 */
export interface RecordingManifestFrame {
  offsetMs: number
  frameKey: string
}

export interface RecordingManifest {
  version: 1
  startedAt: number
  durationMs: number
  frames: RecordingManifestFrame[]
}

export interface ManifestLoadResult {
  manifest: RecordingManifest
  warnings: string[]
}

export class ReplayManifestError extends Error {
  constructor(message: string) {
    super(message)
    this.name = 'ReplayManifestError'
  }
}

type ManifestFetcher = typeof fetch

/**
 * 解析并校验冻结的 Recording manifest。
 *
 * <p>损坏或未知版本必须拒绝，不能猜测格式；frameCount 与 frames.length 不一致时
 * 按契约以 frames 为准，并返回 warning 供页面提示 M2 数据偏差。
 */
export function parseRecordingManifest(
  raw: unknown,
  recording?: Recording,
): ManifestLoadResult {
  if (!isRecord(raw)) {
    throw new ReplayManifestError('manifest 顶层必须是对象')
  }
  if (raw.version !== 1) {
    throw new ReplayManifestError(`不支持的 manifest version：${String(raw.version)}`)
  }
  if (!isSafeInteger(raw.startedAt)) {
    throw new ReplayManifestError('manifest.startedAt 必须是 UTC 毫秒整数')
  }
  if (!isSafeInteger(raw.durationMs) || raw.durationMs < 0) {
    throw new ReplayManifestError('manifest.durationMs 必须是非负整数')
  }
  if (!Array.isArray(raw.frames)) {
    throw new ReplayManifestError('manifest.frames 必须是数组')
  }

  const frames: RecordingManifestFrame[] = []
  const seenKeys = new Set<string>()
  let previousOffset = -1

  for (let index = 0; index < raw.frames.length; index++) {
    const candidate = raw.frames[index]
    if (!isRecord(candidate)) {
      throw new ReplayManifestError(`manifest.frames[${index}] 必须是对象`)
    }
    if (!isSafeInteger(candidate.offsetMs) || candidate.offsetMs < 0) {
      throw new ReplayManifestError(`manifest.frames[${index}].offsetMs 必须是非负整数`)
    }
    if (candidate.offsetMs > raw.durationMs) {
      throw new ReplayManifestError(
        `manifest.frames[${index}].offsetMs 超过 durationMs`,
      )
    }
    if (candidate.offsetMs <= previousOffset) {
      throw new ReplayManifestError('manifest.frames.offsetMs 必须严格递增')
    }
    if (typeof candidate.frameKey !== 'string' || !candidate.frameKey.trim()) {
      throw new ReplayManifestError(`manifest.frames[${index}].frameKey 不能为空`)
    }
    if (seenKeys.has(candidate.frameKey)) {
      throw new ReplayManifestError('manifest.frames.frameKey 必须唯一')
    }

    previousOffset = candidate.offsetMs
    seenKeys.add(candidate.frameKey)
    frames.push({
      offsetMs: candidate.offsetMs,
      frameKey: candidate.frameKey,
    })
  }

  const manifest: RecordingManifest = {
    version: 1,
    startedAt: raw.startedAt,
    durationMs: raw.durationMs,
    frames,
  }
  const warnings: string[] = []

  if (recording?.startedAt != null && recording.startedAt !== manifest.startedAt) {
    throw new ReplayManifestError('manifest.startedAt 与 Recording.startedAt 不一致')
  }
  if (recording?.durationMs != null && recording.durationMs !== manifest.durationMs) {
    throw new ReplayManifestError('manifest.durationMs 与 Recording.durationMs 不一致')
  }
  if (recording?.frameCount != null && recording.frameCount !== frames.length) {
    warnings.push(
      `Recording.frameCount=${recording.frameCount} 与 manifest.frames.length=${frames.length} 不一致，已以 manifest 为准`,
    )
  }

  return { manifest, warnings }
}

/**
 * 页面级 manifest 加载器：同一页面实例对同一清单只发一次请求。
 * 手动刷新时调用 clear() 才会重新获取。
 */
export class RecordingManifestLoader {
  private readonly cache = new Map<string, Promise<ManifestLoadResult>>()
  private readonly fetcher: ManifestFetcher

  constructor(fetcher: ManifestFetcher = globalThis.fetch.bind(globalThis)) {
    this.fetcher = fetcher
  }

  load(recording: Recording): Promise<ManifestLoadResult> {
    const url = recording.manifestUrl?.trim()
    if (!url) {
      return Promise.reject(new ReplayManifestError('Recording.manifestUrl 为空'))
    }
    const cacheKey = recording.manifestKey?.trim() || url
    const existing = this.cache.get(cacheKey)
    if (existing) {
      return existing
    }

    const pending = this.fetchAndParse(url, recording)
    this.cache.set(cacheKey, pending)
    // 失败不应被永久缓存；下一次手动重试仍应允许重新请求。
    pending.catch(() => {
      if (this.cache.get(cacheKey) === pending) {
        this.cache.delete(cacheKey)
      }
    })
    return pending
  }

  clear(): void {
    this.cache.clear()
  }

  private async fetchAndParse(url: string, recording: Recording): Promise<ManifestLoadResult> {
    // manifestUrl 是对象存储预签名地址，不是 /api 业务接口；不能走 request()，
    // 但也不附加 JWT，避免把用户凭证发给对象存储。
    const response = await this.fetcher(url, {
      method: 'GET',
      cache: 'no-store',
    })
    if (!response.ok) {
      throw new ReplayManifestError(`manifest 下载失败：HTTP ${response.status}`)
    }
    let raw: unknown
    try {
      raw = await response.json()
    } catch {
      throw new ReplayManifestError('manifest 不是合法 JSON')
    }
    return parseRecordingManifest(raw, recording)
  }
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
}

function isSafeInteger(value: unknown): value is number {
  return typeof value === 'number' && Number.isSafeInteger(value)
}
