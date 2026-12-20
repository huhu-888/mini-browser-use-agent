/** 契约里的时间是 UTC 毫秒（int64），展示时统一转本地时间。 */
export function formatTime(epochMs?: number | null): string {
  if (!epochMs) {
    return '—'
  }
  const d = new Date(epochMs)
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} `
    + `${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`
}
