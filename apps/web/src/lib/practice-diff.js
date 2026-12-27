/*
 * 面试复盘增强纯函数库（前端零打分对比 & 超长材料按 UTF-8 字节预算摘录）：
 * - 与后端 PracticeDiffService / MaterialExcerptService 保持语义一致；
 * - 严格零主观打分（scoring_enabled = false），绝不编造分数或通过率；
 * - 用于 Demo 模式零网络请求预览及离线单测。
 */

export const SPEAKING_CHARS_PER_MINUTE = 240;
export const DEFAULT_EXCERPT_MAX_UTF8_BYTES = 2048;

const SENTENCE_SPLIT = /[。！？!?；;\r\n]+/;
const ASCII_KEYWORD = /[a-z0-9][a-z0-9_+#.-]{1,31}/g;
const CJK_RUN = /[\u4e00-\u9fff]+/g;
const IGNORANCE_DISCLAIMER = /没用过|没有用过|没接触过|没有接触过|不太清楚|不清楚|不了解|不太了解|不知道|忘记了|记不清|没了解过/;
const GAP_FILLER_PHRASES = [
  '未说明', '没有说明', '缺少', '缺失', '未提及', '没有提及', '未提到', '没有提到',
  '未展开', '没有展开', '建议补充', '需要补充', '可以补充', '请补充', '未解释',
  '没有解释', '未量化', '未给出', '没有给出', '未涵盖', '不够具体', '待补充',
];
const ZH_STOP_BIGRAMS = new Set([
  '如何', '怎么', '什么', '为什', '机制', '原理', '问题', '细节', '情况', '说明',
  '补充', '过程', '方式', '场景', '相关', '具体', '以及', '或者', '没有', '是否', '进行',
]);
const HEADING_LINE = /^(?:#{1,6}\s+.+|第[一二三四五六七八九十0-9]+[章节部分].*|[一二三四五六七八九十]+[、.].+|【[^】]{1,40}】.*)$/;

function splitSentences(text) {
  const clean = String(text ?? '').trim();
  if (!clean) return [];
  return clean.split(SENTENCE_SPLIT).map(part => part.trim()).filter(Boolean);
}

function normalizeSentence(sentence) {
  return String(sentence ?? '').normalize('NFKC').toLowerCase().replace(/\s+/g, ' ').trim();
}

function countSpokenChars(text) {
  if (!text) return 0;
  let count = 0;
  for (const ch of String(text)) {
    if (!/\s/.test(ch)) count += 1;
  }
  return count;
}

function estimateSpeakSeconds(charCount) {
  if (charCount <= 0) return 0;
  return Math.max(1, Math.round((charCount * 60) / SPEAKING_CHARS_PER_MINUTE));
}

function positiveTextOnly(sentences) {
  return sentences
    .filter(sentence => !IGNORANCE_DISCLAIMER.test(sentence))
    .map(sentence => sentence.normalize('NFKC').toLowerCase())
    .join('\n');
}

function extractGapKeywords(rawGap) {
  let cleaned = String(rawGap ?? '').normalize('NFKC').toLowerCase();
  for (const filler of GAP_FILLER_PHRASES) {
    cleaned = cleaned.replaceAll(filler, ' ');
  }
  const keywords = new Set();
  for (const match of cleaned.matchAll(ASCII_KEYWORD)) {
    keywords.add(match[0]);
  }
  for (const match of cleaned.matchAll(CJK_RUN)) {
    const chars = [...match[0]];
    if (chars.length === 2) {
      if (!ZH_STOP_BIGRAMS.has(match[0])) keywords.add(match[0]);
    } else if (chars.length >= 3) {
      for (let i = 0; i + 2 <= chars.length && keywords.size < 16; i += 1) {
        const bigram = chars.slice(i, i + 2).join('');
        if (!ZH_STOP_BIGRAMS.has(bigram)) keywords.add(bigram);
      }
    }
  }
  return [...keywords];
}

function isSufficientlyAddressed(allKeywords, matched) {
  if (!matched.length || !allKeywords.length) return false;
  return (matched.length / allKeywords.length) >= 0.45 || matched.length >= 2;
}

function computeSentenceDiff(orig, rev) {
  const m = Math.min(orig.length, 300);
  const n = Math.min(rev.length, 300);
  const normOrig = orig.slice(0, m).map(normalizeSentence);
  const normRev = rev.slice(0, n).map(normalizeSentence);
  const dp = Array.from({ length: m + 1 }, () => new Array(n + 1).fill(0));
  for (let i = m - 1; i >= 0; i -= 1) {
    for (let j = n - 1; j >= 0; j -= 1) {
      dp[i][j] = normOrig[i] === normRev[j]
        ? dp[i + 1][j + 1] + 1
        : Math.max(dp[i + 1][j], dp[i][j + 1]);
    }
  }
  const items = [];
  let i = 0;
  let j = 0;
  while (i < m && j < n) {
    if (normOrig[i] === normRev[j]) {
      items.push({ change_type: 'UNCHANGED', text: rev[j], original_index: i, revised_index: j });
      i += 1;
      j += 1;
    } else if (dp[i + 1][j] >= dp[i][j + 1]) {
      items.push({ change_type: 'REMOVED', text: orig[i], original_index: i, revised_index: null });
      i += 1;
    } else {
      items.push({ change_type: 'ADDED', text: rev[j], original_index: null, revised_index: j });
      j += 1;
    }
  }
  while (i < orig.length) {
    items.push({ change_type: 'REMOVED', text: orig[i], original_index: i, revised_index: null });
    i += 1;
  }
  while (j < rev.length) {
    items.push({ change_type: 'ADDED', text: rev[j], original_index: null, revised_index: j });
    j += 1;
  }
  return items;
}

/**
 * 纯前端零打分原回答 vs 新版练习稿对照（用于 Demo 体验态，结构与服务端完全对齐）。
 */
export function computeLocalPracticeDiff({ mediaId = '', questionId = '', originalAnswer = '', revisedAnswer = '', gaps = [] } = {}) {
  const orig = String(originalAnswer ?? '').trim();
  const rev = String(revisedAnswer ?? '').trim();
  const origSentences = splitSentences(orig);
  const revSentences = splitSentences(rev);
  const sentenceDiffs = computeSentenceDiff(origSentences, revSentences);

  let added = 0;
  let removed = 0;
  let unchanged = 0;
  for (const item of sentenceDiffs) {
    if (item.change_type === 'ADDED') added += 1;
    else if (item.change_type === 'REMOVED') removed += 1;
    else unchanged += 1;
  }

  const positiveOrig = positiveTextOnly(origSentences);
  const positiveRev = positiveTextOnly(revSentences);
  const gapCoverage = [];
  let addressedCount = 0;
  let remainingCount = 0;

  for (const rawGap of Array.isArray(gaps) ? gaps : []) {
    const cleanGap = String(rawGap ?? '').trim();
    if (!cleanGap) continue;
    const keywords = extractGapKeywords(cleanGap);
    const origMatched = keywords.filter(kw => positiveOrig.includes(kw));
    const revMatched = keywords.filter(kw => positiveRev.includes(kw));
    const revMissing = keywords.filter(kw => !revMatched.includes(kw));
    const addressedOrig = isSufficientlyAddressed(keywords, origMatched);
    const addressedRev = isSufficientlyAddressed(keywords, revMatched);
    const status = addressedRev
      ? 'ADDRESSED'
      : revMatched.length > 0
        ? 'PARTIALLY_ADDRESSED'
        : 'STILL_MISSING';
    if (addressedRev) addressedCount += 1;
    else remainingCount += 1;
    gapCoverage.push({
      gap: cleanGap,
      status,
      addressed_in_original: addressedOrig,
      addressed_in_revised: addressedRev,
      matched_keywords: revMatched,
      missing_keywords: revMissing,
    });
  }

  const origChars = countSpokenChars(orig);
  const revChars = countSpokenChars(rev);
  const origSecs = estimateSpeakSeconds(origChars);
  const revSecs = estimateSpeakSeconds(revChars);

  return {
    media_id: mediaId,
    question_id: questionId,
    mode: 'LOCAL_DEMO_DIFF',
    scoring_enabled: false,
    summary: {
      added_sentence_count: added,
      removed_sentence_count: removed,
      unchanged_sentence_count: unchanged,
      addressed_gap_count: addressedCount,
      remaining_gap_count: remainingCount,
    },
    sentence_diffs: sentenceDiffs,
    gap_coverage: gapCoverage,
    length_comparison: {
      original_char_count: origChars,
      revised_char_count: revChars,
      char_delta: revChars - origChars,
      original_estimated_speak_seconds: origSecs,
      revised_estimated_speak_seconds: revSecs,
      speak_seconds_delta: revSecs - origSecs,
      chars_per_minute_basis: SPEAKING_CHARS_PER_MINUTE,
    },
  };
}

const UTF8_ENCODER = new TextEncoder();

export function utf8ByteLength(text) {
  return UTF8_ENCODER.encode(String(text ?? '')).length;
}

function fitUtf8Prefix(text, maxBytes) {
  let bytes = 0;
  let end = 0;
  for (const ch of text) {
    const len = utf8ByteLength(ch);
    if (bytes + len > maxBytes) break;
    bytes += len;
    end += ch.length;
  }
  return end;
}

function extractQueryTerms(questionText) {
  const norm = String(questionText ?? '').normalize('NFKC').toLowerCase();
  const terms = new Map();
  for (const match of norm.matchAll(ASCII_KEYWORD)) {
    terms.set(match[0], 2.5);
  }
  for (const match of norm.matchAll(CJK_RUN)) {
    const chars = [...match[0]];
    if (chars.length === 1) {
      if (!terms.has(match[0])) terms.set(match[0], 0.8);
      continue;
    }
    for (let i = 0; i + 2 <= chars.length; i += 1) {
      const bigram = chars.slice(i, i + 2).join('');
      if (!ZH_STOP_BIGRAMS.has(bigram) && !terms.has(bigram)) terms.set(bigram, 1.0);
    }
  }
  return [...terms.entries()].map(([term, weight]) => ({ term, weight }));
}

function segmentParagraphs(source) {
  const text = String(source ?? '');
  const blocks = [];
  let heading = null;
  let idx = 0;
  const regex = /\r?\n\r?\n+/g;
  let last = 0;
  let match;
  while ((match = regex.exec(text)) !== null) {
    const raw = text.slice(last, match.index);
    const trimmed = raw.trim();
    if (trimmed) {
      const leadOffset = raw.indexOf(trimmed);
      const charStart = last + leadOffset;
      const charEnd = charStart + trimmed.length;
      const firstLine = trimmed.split(/\r?\n/)[0].trim();
      if (HEADING_LINE.test(firstLine)) heading = firstLine.slice(0, 80);
      blocks.push({ paragraph_index: blocks.length, section_heading: heading, char_start: charStart, char_end: charEnd, text: trimmed });
    }
    last = match.index + match[0].length;
    idx = last;
  }
  if (idx < text.length) {
    const raw = text.slice(idx);
    const trimmed = raw.trim();
    if (trimmed) {
      const leadOffset = raw.indexOf(trimmed);
      const charStart = idx + leadOffset;
      const charEnd = charStart + trimmed.length;
      const firstLine = trimmed.split(/\r?\n/)[0].trim();
      if (HEADING_LINE.test(firstLine)) heading = firstLine.slice(0, 80);
      blocks.push({ paragraph_index: blocks.length, section_heading: heading, char_start: charStart, char_end: charEnd, text: trimmed });
    }
  }
  return blocks;
}

/**
 * 纯前端按 UTF-8 字节预算对超长材料执行按题摘录（用于 Demo 体验态，返回结构与后端 /review/material-excerpts 一致）。
 */
export function selectLocalMaterialExcerpts({ mediaId = '', materials = [], questionText = '', maxUtf8Bytes = DEFAULT_EXCERPT_MAX_UTF8_BYTES } = {}) {
  const budget = Math.max(128, Math.min(65_536, Math.round(Number(maxUtf8Bytes) || DEFAULT_EXCERPT_MAX_UTF8_BYTES)));
  const queryTerms = extractQueryTerms(questionText);
  let totalMaterialBytes = 0;
  let totalSelectedBytes = 0;
  let remainingBudget = budget;
  const materialViews = [];

  for (const mat of Array.isArray(materials) ? materials : []) {
    const sourceText = String(mat?.text ?? '');
    const matBytes = utf8ByteLength(sourceText);
    totalMaterialBytes += matBytes;
    const paragraphs = segmentParagraphs(sourceText);
    const scored = paragraphs.map(p => {
      const normBody = p.text.normalize('NFKC').toLowerCase();
      const normHead = String(p.section_heading || '').normalize('NFKC').toLowerCase();
      let score = 0;
      const matched = [];
      for (const { term, weight } of queryTerms) {
        const inBody = normBody.includes(term);
        const inHead = normHead && normHead.includes(term);
        if (inBody || inHead) {
          matched.push(term);
          if (inBody) score += weight;
          if (inHead) score += weight * 0.8;
        }
      }
      return { ...p, utf8_bytes: utf8ByteLength(p.text), relevance_score: Math.round(score * 10000) / 10000, matched_terms: matched };
    });
    scored.sort((a, b) => (b.relevance_score - a.relevance_score) || (a.paragraph_index - b.paragraph_index));

    const excerpts = [];
    let used = 0;
    for (const candidate of scored) {
      const left = remainingBudget - used;
      if (left <= 0) break;
      if (candidate.utf8_bytes <= left) {
        excerpts.push({
          paragraph_index: candidate.paragraph_index,
          section_heading: candidate.section_heading,
          char_start: candidate.char_start,
          char_end: candidate.char_end,
          utf8_bytes: candidate.utf8_bytes,
          relevance_score: candidate.relevance_score,
          matched_terms: candidate.matched_terms,
          excerpt_text: candidate.text,
        });
        used += candidate.utf8_bytes;
      } else if (!excerpts.length) {
        const prefixLen = fitUtf8Prefix(candidate.text, left);
        if (prefixLen > 0) {
          const fitted = candidate.text.slice(0, prefixLen);
          const fittedBytes = utf8ByteLength(fitted);
          excerpts.push({
            paragraph_index: candidate.paragraph_index,
            section_heading: candidate.section_heading,
            char_start: candidate.char_start,
            char_end: candidate.char_start + prefixLen,
            utf8_bytes: fittedBytes,
            relevance_score: candidate.relevance_score,
            matched_terms: candidate.matched_terms,
            excerpt_text: fitted,
          });
          used += fittedBytes;
        }
        break;
      }
    }
    totalSelectedBytes += used;
    remainingBudget = Math.max(0, budget - totalSelectedBytes);
    const matTruncated = Math.max(0, matBytes - used);
    materialViews.push({
      material_id: mat.material_id || 'demo-mat',
      name: mat.name || '背景材料',
      kind: mat.kind || 'TEXT',
      material_version: Number(mat.material_version) || 1,
      material_sha256: mat.material_sha256 || '',
      total_material_chars: sourceText.length,
      total_material_utf8_bytes: matBytes,
      max_utf8_bytes: budget,
      selected_utf8_bytes: used,
      truncated_material_bytes: matTruncated,
      truncated: matTruncated > 0,
      utf8_budget_utilization: Math.round((used / budget) * 10000) / 10000,
      total_paragraphs: paragraphs.length,
      excerpts,
    });
  }

  const truncatedBytes = Math.max(0, totalMaterialBytes - totalSelectedBytes);
  return {
    media_id: mediaId,
    selection_revision: 1,
    question_text: String(questionText ?? '').trim(),
    max_utf8_bytes: budget,
    total_material_utf8_bytes: totalMaterialBytes,
    total_selected_utf8_bytes: totalSelectedBytes,
    truncated_material_bytes: truncatedBytes,
    truncated: truncatedBytes > 0,
    utf8_budget_utilization: Math.round((totalSelectedBytes / budget) * 10000) / 10000,
    materials: materialViews,
  };
}
