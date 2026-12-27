/*
 * PF-LV-M1 C3: copy text, falling back when the asynchronous clipboard is missing or refuses (some browsers
 * refuse after an await has ended the click's user activation): a hidden textarea and execCommand('copy').
 * Returns true when one of the two reported success; the caller then offers the download instead.
 */
export async function copyText(text, {clipboard = globalThis.navigator?.clipboard, doc = globalThis.document} = {}) {
  try {
    if (clipboard?.writeText) { await clipboard.writeText(text); return true; }
  } catch { /* fall back below */ }
  if (!doc?.body || typeof doc.execCommand !== 'function') return false;
  const area = doc.createElement('textarea');
  area.value = text;
  area.setAttribute('readonly', '');
  area.style.position = 'fixed';
  area.style.opacity = '0';
  doc.body.appendChild(area);
  try {
    area.select();
    return doc.execCommand('copy') === true;
  } catch {
    return false;
  } finally {
    area.remove();
  }
}
