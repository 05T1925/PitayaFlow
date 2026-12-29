import {apiJson} from '../shared/apiClient.js';

const positive = n => Number.isSafeInteger(n) && n > 0;

export function citationTarget(cite) {
  if (!cite?.id || !Number.isSafeInteger(cite.start_ms) || cite.start_ms < 0) return null;
  if (cite.source === 'COURSE_SEGMENT' && cite.video_id && !cite.media_id
      && positive(cite.source_version) && positive(cite.evidence_revision)) {
    return {videoId: cite.video_id, sourceVersion: cite.source_version,
      evidenceRevision: cite.evidence_revision, startMs: cite.start_ms};
  }
  if (cite.source === 'INTERVIEW_TRANSCRIPT' && cite.media_id && !cite.video_id
      && positive(cite.media_version) && positive(cite.transcript_revision)) {
    return {mediaId: cite.media_id, startMs: cite.start_ms};
  }
  return null;
}

export const sessionPath = sid => '/companion/sessions/' + encodeURIComponent(sid);

// Playback may happen long after rendering. Re-read the owner-scoped history so withdrawal,
// changed transcript revisions, and recommendations from another course are checked again.
export async function verifiedTarget(cite, sessionId, token) {
  if (!sessionId || !token || !citationTarget(cite)) return null;
  const session = await apiJson(sessionPath(sessionId), {token});
  if (session?.session_id !== sessionId || session.source_available !== true) return null;
  const fields = ['source', 'id', 'start_ms', 'end_ms', 'text', 'video_id', 'source_version',
    'evidence_revision', 'media_id', 'media_version', 'transcript_revision'];
  const match = session.messages?.some(message => message.citations?.some(candidate =>
    fields.every(key => candidate[key] === cite[key])));
  return match ? citationTarget(cite) : null;
}
