import {apiJson} from '../shared/apiClient.js';

function segment(raw, index) {
  return {
    segment_id: raw.id || raw.segment_id || `segment-${index + 1}`,
    source_type: raw.source_type || raw.origin || 'ASR',
    role: raw.role,
    start_ms: Number(raw.start_ms ?? raw.startMs ?? 0),
    end_ms: Number(raw.end_ms ?? raw.endMs ?? 0),
    text: raw.text || '',
  };
}

function reviewQuestion(q, index) {
  const question = q.question_refs?.[0];
  const answer = q.answer_refs?.[0];
  const lead = answer || question;
  const practice = q.practice_suggestion;
  const card = practice?.available === false ? null : practice?.card || q.practice_card;
  const answerById = new Map((q.answer_refs || []).map(ref => [ref.segment_id, ref]));
  const coveredPoints = (q.covered_points || []).map(point => {
    if (typeof point === 'string') return { summary: point, segment_id: null, start_ms: null };
    const matched = point?.segment_id ? answerById.get(point.segment_id) : null;
    return {
      summary: point?.summary || point?.quote || '',
      segment_id: point?.segment_id || null,
      start_ms: matched?.start_ms ?? null,
    };
  }).filter(item => item.summary);
  return {
    id: q.id || `rev-q-${index + 1}`,
    title: question?.text || q.title || `第 ${index + 1} 题`,
    status: q.status || 'await_confirmation',
    start_ms: lead?.start_ms ?? null,
    end_ms: lead?.end_ms ?? null,
    quote_text: lead?.text || '',
    quote_kind: answer ? '回答片段' : '提问片段',
    covered_points: coveredPoints,
    quality_diagnosis: q.quality_diagnosis?.ai_label === 'AI_SUGGESTION' ? q.quality_diagnosis : null,
    gaps: q.gaps || [],
    advice: q.advice || q.reason || '',
    practice_prompt: card?.follow_up || '',
    practice_outline: card?.next_step || '',
  };
}

// Always read a new snapshot on entry. A material or practice edit can invalidate the
// report even when the transcript revision is unchanged. The detail is the final check.
export async function readWorkbenchSource(source, token, signal) {
  const id = encodeURIComponent(source.id);
  const read = path => apiJson(path, { token, signal });
  if (source.kind === 'VIDEO') {
    const namespace = token ? '/videos/' : '/public/videos/';
    const list = await read(`${namespace}${id}/segments?sourceVersion=${source.source_version}`);
    return { segments: list.map(segment) };
  }

  let transcript;
  try {
    transcript = await read(`/media/${id}/transcript`);
  } catch (error) {
    if (error.status === 404) return { segments: [] };
    throw error;
  }
  const snapshot = { segments: transcript.segments.map(segment), revision: transcript.revision };
  const list = await read(`/media/${id}/review`);
  const successful = list.filter(item => item.status === 'SUCCEEDED');
  const latest = successful.find(item =>
    item.stale === false && item.source_revision === snapshot.revision && item.task_id);
  if (!latest) return { ...snapshot, stale: successful.length > 0 };

  const detail = await read(`/media/${id}/review/${encodeURIComponent(latest.task_id)}`);
  if (detail.stale !== false || detail.status !== 'SUCCEEDED' || detail.task_id !== latest.task_id ||
      (detail.report?.source_revision !== undefined && detail.report.source_revision !== snapshot.revision)) {
    return { ...snapshot, stale: true };
  }
  return {
    ...snapshot,
    reviewTaskId: latest.task_id,
    questions: detail.report.questions.map(reviewQuestion),
  };
}
