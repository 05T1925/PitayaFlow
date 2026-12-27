/**
 * PF-REPORT-01 D: the name of the file a reader receives.
 *
 * The export used to be `question-review-<uuid>.txt`, which is the one thing a reader sees before
 * opening it and the one thing nobody can recognise in a downloads folder. The name is now
 * `<录音名>-复盘-<日期>.txt`, built from data the panel already has.
 *
 * Everything here is a pure function so the edge cases (Chinese names, 200-character names, names
 * with path separators or Windows-reserved characters, a report without a timestamp) can be
 * asserted without a browser.
 */
/** Long enough for a real title, short enough for Windows' 255-byte file name with the suffix. */
export const MAX_STEM_CHARS = 60;
/** Path separators and the characters Windows refuses in a name. */
const ILLEGAL = /[\\/:*?"<>|]/g;
/** Control characters cannot be typed into a name; they are replaced before the regex above runs. */
const isControl = character => {
  const code = character.codePointAt(0);
  return code < 0x20 || code === 0x7f;
};

/** `synthetic-interview.wav` → `synthetic-interview`; never empty, never a path. */
export function mediaShortName(filename) {
  const base = String(filename ?? '').replace(/^.*[\\/]/, '');
  const dot = base.lastIndexOf('.');
  const stem = dot > 0 ? base.slice(0, dot) : base;
  const cleaned = [...stem]
    .map(character => (isControl(character) ? '-' : character))
    .join('')
    .replace(ILLEGAL, '-')
    .replace(/\s+/g, ' ')
    .replace(/-{2,}/g, '-')
    .replace(/^[-\s.]+|[-\s.]+$/g, '');
  // Count characters, not UTF-16 units, so a 60-character Chinese name is not cut mid-surrogate.
  const cut = [...cleaned].slice(0, MAX_STEM_CHARS).join('').replace(/[-\s.]+$/g, '');
  return cut || '未命名录音';
}

/** Browser-local calendar date of the stored result; never substitute the download date. */
export function exportDate(createdAt) {
  const parsed = typeof createdAt === 'number' ? createdAt : typeof createdAt === 'string' ? Date.parse(createdAt) : Number.NaN;
  if (!Number.isFinite(parsed)) return '日期未记录';
  const parts = new Intl.DateTimeFormat('en', {year:'numeric', month:'2-digit', day:'2-digit'}).formatToParts(parsed);
  return ['year','month','day'].map(type => parts.find(part => part.type === type).value).join('');
}

/** The download name: `<录音名>-复盘-<日期>.txt`. */
export function exportFileName({ mediaName, createdAt } = {}) {
  return `${mediaShortName(mediaName)}-复盘-${exportDate(createdAt)}.txt`;
}
