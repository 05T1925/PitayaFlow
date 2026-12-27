const MAX_SUMMARY_LENGTH = 240;
const MAX_QUESTION_LENGTH = 240;
const MAX_NOTE_LENGTH = 4000;
const MAX_CITATIONS = 12;

function cleanText(value, maxLength) {
  return String(value ?? '').trim().slice(0, maxLength);
}

function positiveInteger(value, field) {
  const number = Number(value);
  if (!Number.isSafeInteger(number) || number < 0) throw new TypeError(field + ' must be a non-negative integer');
  return number;
}

export function formatCourseNoteSummary(note, maxLength = MAX_SUMMARY_LENGTH) {
  const limit = Math.max(40, Math.min(MAX_SUMMARY_LENGTH, Number(maxLength) || MAX_SUMMARY_LENGTH));
  const title = cleanText(note?.title || note?.video_title || '课程笔记', 120);
  const chapters = Array.isArray(note?.chapters) ? note.chapters.length : Number(note?.total_chapters) || 0;
  const mode = note?.generation_mode === 'MODEL_GENERATED' ? '模型归纳' : '本地抽取';
  const summary = title + ' · ' + chapters + ' 章 · ' + mode;
  return summary.length <= limit ? summary : summary.slice(0, Math.max(0, limit - 1)) + '…';
}

export function extractTimedCitations(note) {
  const citations = [];
  for (const chapter of Array.isArray(note?.chapters) ? note.chapters : []) {
    const chapterTitle = cleanText(chapter?.title || '', MAX_QUESTION_LENGTH);
    const points = [
      ...(Array.isArray(chapter?.key_points) ? chapter.key_points : []),
      ...(Array.isArray(chapter?.self_test) ? chapter.self_test : []),
      ...(Array.isArray(chapter?.mistakes) ? chapter.mistakes : []),
      ...(Array.isArray(chapter?.points) ? chapter.points : []),
      ...(Array.isArray(chapter?.quiz) ? chapter.quiz : []),
    ];
    for (const point of points) {
      for (const citation of Array.isArray(point?.citations) ? point.citations : []) {
        const segmentId = positiveInteger(citation?.segment_id ?? citation?.segmentId, 'segmentId');
        const startMs = positiveInteger(citation?.start_ms ?? citation?.startMs ?? 0, 'startMs');
        citations.push({
          segmentId,
          startMs,
          question: cleanText(point?.question || point?.title || chapterTitle || '课程要点', MAX_QUESTION_LENGTH),
          note: cleanText(point?.answer || point?.text || point?.explanation || '', MAX_NOTE_LENGTH),
        });
        if (citations.length >= MAX_CITATIONS) return citations;
      }
    }
  }
  return citations;
}

export function buildLearningCardPayload({videoId, sourceVersion, citation, question, note}) {
  const cleanVideoId = cleanText(videoId, 128);
  if (!cleanVideoId || /[\r\n]/.test(cleanVideoId)) throw new TypeError('videoId is required');
  const version = positiveInteger(sourceVersion, 'sourceVersion');
  if (!citation || typeof citation !== 'object') throw new TypeError('citation is required');
  const segmentId = positiveInteger(citation.segmentId ?? citation.segment_id, 'segmentId');
  const body = {
    videoId: cleanVideoId,
    sourceVersion: version,
    segmentId,
    source_kind: 'COURSE_NOTE',
    question: cleanText(question || citation.question, MAX_QUESTION_LENGTH),
    note: cleanText(note || citation.note, MAX_NOTE_LENGTH),
  };
  if (!body.question || !body.note) throw new TypeError('question and note are required');
  return body;
}

export const STUDY_CLIENT_LIMITS = Object.freeze({MAX_SUMMARY_LENGTH, MAX_QUESTION_LENGTH, MAX_NOTE_LENGTH, MAX_CITATIONS});
