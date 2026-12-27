/**
 * PF-MEDIA-03: plain-text timestamp → seekable segment.
 *
 * Timestamp parser contract:
 * bracketed `[mm:ss]` / `[h:mm:ss]` and standalone natural `mm:ss` / `h:mm:ss` labels are
 * recognised. Minutes and seconds must be < 60 and the total must be a safe integer, so
 * malformed values stay text. Alphanumeric, path, query and version boundaries stay plain text.
 *
 * The parser is deliberately DOM-free; `linkifyElement` is the optional DOM adapter and
 * skips code/pre/link/image nodes so quoted code or links are never rewritten.
 */

// Two regexes on purpose: the scanner keeps `lastIndex` while iterating, so the label
// parser must not share it (resetting a shared global regex restarts the scan forever).
const TIMESTAMP_SCAN = /\[(?:(\d{1,2}):)?(\d{1,2}):(\d{2})\]|(?<![\p{L}\p{N}_./?=&])(?:(\d{1,2}):)?(\d{1,2}):(\d{2})(?![\p{L}\p{N}_./?=&])/gu;
const TIMESTAMP_LABEL = /^(?:\[(?:(\d{1,2}):)?(\d{1,2}):(\d{2})\]|(?:(\d{1,2}):)?(\d{1,2}):(\d{2}))$/u;
export const MAX_TIMESTAMP_MS = 24 * 60 * 60 * 1000;
const SKIP_TAGS = new Set(['CODE', 'PRE', 'A', 'IMG', 'SCRIPT', 'STYLE', 'BUTTON', 'TEXTAREA']);

function toStartMs(hoursText, minutesText, secondsText) {
  const hours = hoursText === undefined ? null : Number(hoursText);
  const minutes = Number(minutesText);
  const seconds = Number(secondsText);
  if (!Number.isInteger(minutes) || !Number.isInteger(seconds)) return null;
  if (minutes >= 60 || seconds >= 60) return null;
  if (hours !== null && (!Number.isInteger(hours) || hours >= 24)) return null;
  const startMs = ((hours ?? 0) * 3600 + minutes * 60 + seconds) * 1000;
  if (!Number.isSafeInteger(startMs) || startMs < 0 || startMs > MAX_TIMESTAMP_MS) return null;
  return startMs;
}

/**
 * @returns {{startMs:number,label:string}|null} null when the label is out of range
 */
export function parseTimestampLabel(label) {
  const text = String(label ?? '');
  const match = TIMESTAMP_LABEL.exec(text);
  if (!match) return null;
  const startMs = toStartMs(match[1] ?? match[4], match[2] ?? match[5], match[3] ?? match[6]);
  return startMs === null ? null : {startMs, label: text};
}

/**
 * Split plain text into text/timestamp segments.
 * @returns {Array<{type:'text',text:string}|{type:'timestamp',text:string,startMs:number}>}
 */
export function parseTimestamps(text, options = {}) {
  const source = String(text ?? '');
  const maxMs = Number.isFinite(options.maxMs) ? options.maxMs : MAX_TIMESTAMP_MS;
  const parts = [];
  const pushText = value => {
    if (!value) return;
    const last = parts[parts.length - 1];
    if (last && last.type === 'text') last.text += value;
    else parts.push({type: 'text', text: value});
  };
  let index = 0;
  TIMESTAMP_SCAN.lastIndex = 0;
  for (let match = TIMESTAMP_SCAN.exec(source); match; match = TIMESTAMP_SCAN.exec(source)) {
    pushText(source.slice(index, match.index));
    index = match.index + match[0].length;
    const bracketed = match[0].startsWith('[');
    const startMs = toStartMs(
      bracketed ? match[1] : match[4],
      bracketed ? match[2] : match[5],
      bracketed ? match[3] : match[6],
    );
    if (startMs !== null && startMs <= maxMs) parts.push({type: 'timestamp', text: match[0], startMs});
    else pushText(match[0]);
  }
  pushText(source.slice(index));
  return parts;
}

function skipped(node) {
  for (let current = node; current && current.nodeType === 1; current = current.parentElement) {
    if (SKIP_TAGS.has(current.tagName)) return true;
  }
  return false;
}

/**
 * Rewrite timestamps inside a DOM subtree into `<button class="ts-link">` elements.
 * Skips code/pre/a/img/script/style/button/textarea so quoted material stays untouched.
 * @returns {number} how many seek links were created
 */
export function linkifyElement(root, onSeek, options = {}) {
  if (!root || typeof document === 'undefined') return 0;
  const doc = root.ownerDocument || document;
  const walker = doc.createTreeWalker(root, 4 /* NodeFilter.SHOW_TEXT */);
  const targets = [];
  for (let node = walker.nextNode(); node; node = walker.nextNode()) {
    if (!node.nodeValue) continue;
    if (skipped(node.parentElement)) continue;
    if (parseTimestamps(node.nodeValue, options).every(part => part.type === 'text')) continue;
    targets.push(node);
  }
  let created = 0;
  for (const node of targets) {
    const parts = parseTimestamps(node.nodeValue, options);
    if (parts.every(part => part.type === 'text')) continue;
    const fragment = doc.createDocumentFragment();
    for (const part of parts) {
      if (part.type === 'text') {
        fragment.appendChild(doc.createTextNode(part.text));
        continue;
      }
      const button = doc.createElement('button');
      button.type = 'button';
      button.className = 'ts-link';
      button.dataset.startMs = String(part.startMs);
      button.textContent = part.text;
      if (typeof onSeek === 'function') button.addEventListener('click', () => onSeek(part.startMs));
      fragment.appendChild(button);
      created++;
    }
    node.parentNode?.replaceChild(fragment, node);
  }
  return created;
}
