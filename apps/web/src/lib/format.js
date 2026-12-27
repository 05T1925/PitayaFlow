// PF-STD-01: one implementation per format. Callers pass already-validated numbers;
// null/undefined display decisions stay at the component boundary (VideoCard).
const pad = value => String(value).padStart(2, '0')

/** Card duration: MM:SS, or H:MM:SS from one hour. 0 -> 00:00, 60000 -> 01:00, 3600000 -> 1:00:00. */
export function formatDuration(ms) {
  const total = Math.max(0, Math.floor(ms / 1000))
  const hours = Math.floor(total / 3600)
  const body = `${pad(Math.floor(total / 60) % 60)}:${pad(total % 60)}`
  return hours > 0 ? `${hours}:${body}` : body
}

/** Transcript/segment position: MM:SS, optionally milliseconds. Never expands to hours. */
export function formatStamp(ms, {millis = false} = {}) {
  const value = Math.max(0, Math.floor(ms))
  const total = Math.floor(value / 1000)
  const body = `${pad(Math.floor(total / 60))}:${pad(total % 60)}`
  return millis ? `${body}.${String(value % 1000).padStart(3, '0')}` : body
}

/** Rounded clock for metadata where sub-second precision is noise. */
export function formatClock(ms) {
  const total = Math.round(ms / 1000)
  return `${pad(Math.floor(total / 60))}:${pad(total % 60)}`
}

/** Counts: raw under 10k, one decimal above (1.0万 / 1.2万 / 1.0亿). */
export function formatCount(value) {
  if (value >= 100_000_000) return `${(value / 100_000_000).toFixed(1)}亿`
  if (value >= 10_000) return `${(value / 10_000).toFixed(1)}万`
  return String(value)
}

/** Course-notes timecode: 75m03s -> 1:15:03 in UI, or 01:15:03 when padHours=true (export). */
export function formatTimecode(ms, {padHours = false} = {}) {
  const total = Math.max(0, Math.floor(ms / 1000))
  const hours = Math.floor(total / 3600)
  const mins = Math.floor(total / 60) % 60
  const secs = total % 60
  if (padHours) return `${pad(hours)}:${pad(mins)}:${pad(secs)}`
  return hours > 0 ? `${hours}:${pad(mins)}:${pad(secs)}` : `${pad(mins)}:${pad(secs)}`
}

/** ISO timestamp for display; invalid input is returned unchanged (external data boundary). */
export function formatDateTime(iso, options = {}) {
  const date = new Date(iso)
  if (Number.isNaN(date.getTime())) return iso
  return new Intl.DateTimeFormat('zh-CN', {dateStyle: 'short', timeStyle: 'short', ...options}).format(date)
}
