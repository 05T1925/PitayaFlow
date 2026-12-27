// PF-S3-03: the client half of idempotent danmu sends.
// A send is identified by a clientEventId. A retry after a failure whose outcome is unknown (network
// error, 5xx) repeats the very same request — same id, same version, same playback position — so the
// server answers with the row it may already have stored instead of writing a second one. Success, a
// definitive refusal (4xx) or changed text start a new send with a new id.

function newEventId() {
  return crypto.randomUUID()
}

/**
 * The send to issue now: the pending one when this is a retry of it (same video, version and trimmed
 * text), otherwise a new send at `playbackMs` with a fresh id.
 */
export function prepareDanmuSend(pending, {videoId, sourceVersion, text, playbackMs}, createId = newEventId) {
  const trimmed = String(text ?? '').trim()
  if (pending && pending.videoId === videoId && pending.sourceVersion === sourceVersion && pending.text === trimmed) return pending
  return {videoId, sourceVersion, text: trimmed, playbackMs, clientEventId: createId()}
}

/** Request body of POST /videos/{id}/danmu for one send. */
export function danmuBody(send) {
  return {sourceVersion: send.sourceVersion, playbackMs: send.playbackMs, text: send.text, clientEventId: send.clientEventId}
}

/** True when the outcome is unknown (no HTTP status, or a 5xx): keep the send so a retry reuses its id. */
export function retryableDanmuFailure(failure) {
  const status = failure?.status
  return typeof status !== 'number' || status >= 500
}
