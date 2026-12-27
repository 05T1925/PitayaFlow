/**
 * Original lightweight SVG visual assets for PitayaFlow's panoramic hero banner,
 * 12 course covers, and keyframe slide thumbnails.
 * Zero external image dependencies; razor-sharp on Retina displays and GitHub Pages.
 */

function toSvgUri(svg) {
  return `data:image/svg+xml;charset=utf-8,${encodeURIComponent(svg.replace(/\s+/g, ' ').trim())}`;
}

function escapeXml(str) {
  return String(str || '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;');
}

export const BANNER_LIGHT = toSvgUri(`
<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1440 210" preserveAspectRatio="xMidYMid slice">
  <defs>
    <linearGradient id="skyL" x1="0" y1="0" x2="1" y2="1">
      <stop offset="0%" stop-color="#f6efe6"/>
      <stop offset="48%" stop-color="#e4f2f7"/>
      <stop offset="100%" stop-color="#fde8ef"/>
    </linearGradient>
    <radialGradient id="sunL" cx="72%" cy="34%" r="28%">
      <stop offset="0%" stop-color="#fff9eb" stop-opacity="0.96"/>
      <stop offset="55%" stop-color="#ffd6e3" stop-opacity="0.45"/>
      <stop offset="100%" stop-color="#ffd6e3" stop-opacity="0"/>
    </radialGradient>
    <linearGradient id="m1L" x1="0" y1="0" x2="0" y2="1">
      <stop offset="0%" stop-color="#91c7d8" stop-opacity="0.62"/>
      <stop offset="100%" stop-color="#6ca4bc" stop-opacity="0.72"/>
    </linearGradient>
    <linearGradient id="m2L" x1="0" y1="0" x2="0" y2="1">
      <stop offset="0%" stop-color="#5d968a" stop-opacity="0.74"/>
      <stop offset="100%" stop-color="#3c6f68" stop-opacity="0.86"/>
    </linearGradient>
    <linearGradient id="waterL" x1="0" y1="0" x2="1" y2="0">
      <stop offset="0%" stop-color="#cde4e7" stop-opacity="0.88"/>
      <stop offset="55%" stop-color="#eef5f7" stop-opacity="0.82"/>
      <stop offset="100%" stop-color="#f8dde7" stop-opacity="0.85"/>
    </linearGradient>
  </defs>
  <rect width="1440" height="210" fill="url(#skyL)"/>
  <rect width="1440" height="210" fill="url(#sunL)"/>
  <circle cx="1038" cy="70" r="34" fill="#fffdf6" opacity="0.92"/>
  <path d="M0 142 Q180 84 370 118 T760 104 T1140 120 T1440 88 L1440 210 L0 210 Z" fill="url(#m1L)"/>
  <path d="M0 164 Q220 112 450 144 T920 132 T1320 148 L1440 136 L1440 210 L0 210 Z" fill="url(#m2L)"/>
  <rect y="156" width="1440" height="54" fill="url(#waterL)"/>
  <path d="M560 176 Q710 168 860 176 T1160 174" fill="none" stroke="#ffffff" stroke-width="2" opacity="0.72"/>
  <path d="M620 189 Q770 183 920 189" fill="none" stroke="#ffffff" stroke-width="1.5" opacity="0.52"/>
  <g transform="translate(765,142)" opacity="0.92">
    <path d="M-18 14 L18 14 L12 20 L-12 20 Z" fill="#4b5563"/>
    <path d="M0 -18 L0 14 L15 11 Z" fill="#fb7299"/>
    <path d="M-2 -14 L-2 14 L-12 11 Z" fill="#00aeec" opacity="0.88"/>
  </g>
  <g stroke="#00aeec" stroke-width="1.2" opacity="0.34" fill="none">
    <path d="M140 52 L220 74 L306 46 L382 68"/>
    <circle cx="140" cy="52" r="3" fill="#00aeec"/>
    <circle cx="220" cy="74" r="3" fill="#fb7299"/>
    <circle cx="306" cy="46" r="3" fill="#00aeec"/>
    <circle cx="382" cy="68" r="2.5" fill="#fb7299"/>
  </g>
  <g fill="#475569" opacity="0.35">
    <path d="M540 58 q6 -6 12 0 q6 -6 12 0" fill="none" stroke="#475569" stroke-width="1.4"/>
    <path d="M582 44 q5 -5 10 0 q5 -5 10 0" fill="none" stroke="#475569" stroke-width="1.2"/>
  </g>
</svg>`);

export const BANNER_DARK = toSvgUri(`
<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1440 210" preserveAspectRatio="xMidYMid slice">
  <defs>
    <linearGradient id="skyD" x1="0" y1="0" x2="1" y2="1">
      <stop offset="0%" stop-color="#141824"/>
      <stop offset="50%" stop-color="#192334"/>
      <stop offset="100%" stop-color="#281a28"/>
    </linearGradient>
    <radialGradient id="auroraD" cx="72%" cy="34%" r="36%">
      <stop offset="0%" stop-color="#fb7299" stop-opacity="0.38"/>
      <stop offset="48%" stop-color="#00aeec" stop-opacity="0.2"/>
      <stop offset="100%" stop-color="#00aeec" stop-opacity="0"/>
    </radialGradient>
  </defs>
  <rect width="1440" height="210" fill="url(#skyD)"/>
  <rect width="1440" height="210" fill="url(#auroraD)"/>
  <circle cx="1038" cy="70" r="30" fill="#fde4ec" opacity="0.88"/>
  <path d="M0 142 Q180 84 370 118 T760 104 T1140 120 T1440 88 L1440 210 L0 210 Z" fill="#1e2c3f" opacity="0.86"/>
  <path d="M0 164 Q220 112 450 144 T920 132 T1320 148 L1440 136 L1440 210 L0 210 Z" fill="#16202e" opacity="0.94"/>
  <rect y="156" width="1440" height="54" fill="#111622" opacity="0.9"/>
  <path d="M560 176 Q710 168 860 176 T1160 174" fill="none" stroke="#fb7299" stroke-width="1.8" opacity="0.42"/>
  <g stroke="#00aeec" stroke-width="1.2" opacity="0.45" fill="none">
    <path d="M140 52 L220 74 L306 46 L382 68"/>
    <circle cx="140" cy="52" r="3" fill="#00aeec"/>
    <circle cx="220" cy="74" r="3" fill="#fb7299"/>
    <circle cx="306" cy="46" r="3" fill="#00aeec"/>
    <circle cx="382" cy="68" r="2.5" fill="#fb7299"/>
  </g>
</svg>`);

const COVER_PALETTES = {
  sunset: ['#1e1b3a', '#6b2848', '#fb7299', '#ffd4a3'],
  ocean: ['#0d1e33', '#12466b', '#00aeec', '#9ef0ff'],
  emerald: ['#0e2524', '#16524b', '#10b981', '#a7f3d0'],
  indigo: ['#17153b', '#312c7c', '#6366f1', '#c7d2fe'],
  amber: ['#2b1b12', '#7c3a14', '#f59e0b', '#fde68a'],
  crimson: ['#281320', '#701d42', '#ec4899', '#fbcfe8'],
};

function motifSvg(motif, accent, glow) {
  if (motif === 'raft') {
    return `
      <g stroke="${glow}" stroke-width="2" fill="none" opacity="0.82">
        <line x1="170" y1="150" x2="320" y2="92"/>
        <line x1="170" y1="150" x2="320" y2="210"/>
        <line x1="320" y1="92" x2="470" y2="150" stroke-dasharray="6 5"/>
        <line x1="320" y1="210" x2="470" y2="150"/>
      </g>
      <circle cx="170" cy="150" r="24" fill="${accent}" opacity="0.92"/>
      <circle cx="320" cy="92" r="18" fill="${glow}" opacity="0.85"/>
      <circle cx="320" cy="210" r="18" fill="${glow}" opacity="0.85"/>
      <circle cx="470" cy="150" r="22" fill="${accent}" opacity="0.88"/>
      <text x="170" y="155" text-anchor="middle" fill="#fff" font-size="11" font-family="sans-serif" font-weight="700">Leader</text>
      <text x="470" y="155" text-anchor="middle" fill="#fff" font-size="11" font-family="sans-serif" font-weight="700">Log</text>`;
  }
  if (motif === 'wave') {
    const bars = [26, 48, 72, 92, 64, 42, 84, 108, 78, 52, 96, 66, 44, 80, 58, 36];
    return bars.map((h, i) =>
      `<rect x="${120 + i * 26}" y="${168 - h / 2}" width="14" height="${h}" rx="7" fill="${i % 3 === 0 ? accent : glow}" opacity="${i % 2 === 0 ? '0.9' : '0.68'}"/>`,
    ).join('');
  }
  if (motif === 'flame') {
    return `
      <rect x="96" y="88" width="448" height="24" rx="6" fill="${accent}" opacity="0.88"/>
      <rect x="96" y="122" width="310" height="24" rx="6" fill="${glow}" opacity="0.82"/>
      <rect x="416" y="122" width="128" height="24" rx="6" fill="${accent}" opacity="0.62"/>
      <rect x="132" y="156" width="210" height="24" rx="6" fill="${accent}" opacity="0.78"/>
      <rect x="352" y="156" width="150" height="24" rx="6" fill="${glow}" opacity="0.65"/>
      <rect x="170" y="190" width="140" height="22" rx="6" fill="${glow}" opacity="0.86"/>`;
  }
  if (motif === 'code') {
    return `
      <rect x="116" y="74" width="408" height="162" rx="14" fill="#0b1020" fill-opacity="0.62" stroke="${glow}" stroke-opacity="0.35"/>
      <circle cx="140" cy="94" r="5" fill="#fb7299"/><circle cx="158" cy="94" r="5" fill="#f59e0b"/><circle cx="176" cy="94" r="5" fill="#10b981"/>
      <rect x="140" y="118" width="170" height="10" rx="5" fill="${accent}" opacity="0.9"/>
      <rect x="140" y="140" width="290" height="9" rx="4.5" fill="${glow}" opacity="0.7"/>
      <rect x="164" y="160" width="240" height="9" rx="4.5" fill="#ffffff" opacity="0.55"/>
      <rect x="164" y="180" width="190" height="9" rx="4.5" fill="${accent}" opacity="0.72"/>
      <rect x="140" y="200" width="130" height="9" rx="4.5" fill="${glow}" opacity="0.85"/>`;
  }
  if (motif === 'donut') {
    return `
      <circle cx="240" cy="154" r="54" fill="none" stroke="#ffffff" stroke-opacity="0.16" stroke-width="18"/>
      <circle cx="240" cy="154" r="54" fill="none" stroke="${accent}" stroke-width="18" stroke-dasharray="195 340" transform="rotate(-90 240 154)"/>
      <circle cx="240" cy="154" r="54" fill="none" stroke="${glow}" stroke-width="18" stroke-dasharray="115 340" stroke-dashoffset="-200" transform="rotate(-90 240 154)"/>
      <rect x="342" y="114" width="176" height="14" rx="7" fill="${accent}" opacity="0.86"/>
      <rect x="342" y="142" width="142" height="12" rx="6" fill="${glow}" opacity="0.78"/>
      <rect x="342" y="168" width="112" height="12" rx="6" fill="#ffffff" opacity="0.6"/>
      <rect x="342" y="194" width="154" height="10" rx="5" fill="${glow}" opacity="0.45"/>`;
  }
  // Scenic tech mountain default
  return `
    <circle cx="476" cy="96" r="38" fill="${glow}" opacity="0.85"/>
    <path d="M0 246 Q150 158 310 202 T640 170 L640 360 L0 360 Z" fill="${accent}" opacity="0.34"/>
    <path d="M0 282 Q210 206 420 252 T640 226 L640 360 L0 360 Z" fill="#090d16" opacity="0.56"/>`;
}

export function makeCourseCover({ palette = 'ocean', motif = 'raft', tag = '硬核精讲', subtitle = '' }) {
  const [c1, c2, accent, glow] = COVER_PALETTES[palette] || COVER_PALETTES.ocean;
  const subClean = String(subtitle || '').trim();
  const subLabel = subClean.length > 26 ? `${subClean.slice(0, 25)}…` : subClean;
  const subBadge = subLabel
    ? `<rect x="24" y="290" width="${Math.min(540, Math.max(120, subLabel.length * 13 + 32))}" height="28" rx="8" fill="#080c14" fill-opacity="0.58" stroke="${glow}" stroke-opacity="0.32"/>
  <text x="38" y="308" fill="#f3f6fb" font-size="12" font-family="sans-serif" font-weight="600">${escapeXml(subLabel)}</text>`
    : '';
  return toSvgUri(`
<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 640 360">
  <defs>
    <linearGradient id="bg" x1="0" y1="0" x2="1" y2="1">
      <stop offset="0%" stop-color="${c1}"/>
      <stop offset="100%" stop-color="${c2}"/>
    </linearGradient>
    <radialGradient id="gl" cx="76%" cy="22%" r="58%">
      <stop offset="0%" stop-color="${accent}" stop-opacity="0.42"/>
      <stop offset="100%" stop-color="${accent}" stop-opacity="0"/>
    </radialGradient>
    <linearGradient id="scrim" x1="0" y1="0" x2="0" y2="1">
      <stop offset="55%" stop-color="#000000" stop-opacity="0"/>
      <stop offset="100%" stop-color="#000000" stop-opacity="0.62"/>
    </linearGradient>
  </defs>
  <rect width="640" height="360" fill="url(#bg)"/>
  <rect width="640" height="360" fill="url(#gl)"/>
  <g opacity="0.12" stroke="#ffffff" stroke-width="1">
    <line x1="0" y1="90" x2="640" y2="90"/><line x1="0" y1="180" x2="640" y2="180"/><line x1="0" y1="270" x2="640" y2="270"/>
    <line x1="160" y1="0" x2="160" y2="360"/><line x1="320" y1="0" x2="320" y2="360"/><line x1="480" y1="0" x2="480" y2="360"/>
  </g>
  ${motifSvg(motif, accent, glow)}
  <rect width="640" height="360" fill="url(#scrim)"/>
  <rect x="24" y="20" width="${Math.max(88, tag.length * 11 + 26)}" height="28" rx="14" fill="#000000" fill-opacity="0.48" stroke="${glow}" stroke-opacity="0.5"/>
  <text x="38" y="38" fill="#ffffff" font-size="12.5" font-family="sans-serif" font-weight="700">${escapeXml(tag)}</text>
  ${subBadge}
</svg>`);
}

export function makeKeyframeThumb({ palette = 'ocean', idx = 1, title = '关键帧' }) {
  const [c1, c2, accent, glow] = COVER_PALETTES[palette] || COVER_PALETTES.ocean;
  const label = title.length > 16 ? `${title.slice(0, 15)}…` : title;
  return toSvgUri(`
<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 320 180">
  <defs>
    <linearGradient id="kbg" x1="0" y1="0" x2="1" y2="1">
      <stop offset="0%" stop-color="${c1}"/>
      <stop offset="100%" stop-color="${c2}"/>
    </linearGradient>
  </defs>
  <rect width="320" height="180" fill="url(#kbg)"/>
  <rect x="18" y="18" width="284" height="112" rx="10" fill="#0b1020" fill-opacity="0.52" stroke="${glow}" stroke-opacity="0.35"/>
  <rect x="34" y="38" width="${120 + (idx % 3) * 38}" height="10" rx="5" fill="${accent}" opacity="0.9"/>
  <rect x="34" y="60" width="220" height="8" rx="4" fill="${glow}" opacity="0.65"/>
  <rect x="34" y="78" width="180" height="8" rx="4" fill="#ffffff" opacity="0.48"/>
  <rect x="34" y="96" width="140" height="8" rx="4" fill="${accent}" opacity="0.55"/>
  <text x="18" y="156" fill="#ffffff" font-size="13" font-family="sans-serif" font-weight="600">${escapeXml(label)}</text>
</svg>`);
}
