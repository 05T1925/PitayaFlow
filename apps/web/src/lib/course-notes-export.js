import {formatTimecode} from './format.js'

function citationTag(cite) {
  if (!cite) return ''
  const start = formatTimecode(Number(cite.start_ms) || 0, {padHours: true})
  const end = formatTimecode(Number(cite.end_ms) || 0, {padHours: true})
  const precision = cite.time_precision === 'UTTERANCE' ? '句级' : '片段级'
  return `[${start}–${end} · 讲解转写 · ${precision}]`
}

function citationList(citations) {
  if (!Array.isArray(citations) || !citations.length) return ''
  return ' ' + citations.map(citationTag).filter(Boolean).join(' ')
}

/**
 * Pure deterministic Markdown export for course notes (no model call, UTF-8 safe).
 */
export function exportCourseNotesMarkdown(notes) {
  if (!notes) return ''
  const title = notes.video_title || notes.video_id || '课程视频'
  const lines = [
    `# ${title} · 课程笔记`,
    '',
    `- 视频版本：v${notes.source_version ?? 1}`,
    `- 分章规则：${notes.plan_rule || 'chapter-plan-1'}`,
    `- 生成模式：${notes.generation_mode === 'MODEL_GENERATED' ? '模型归纳（引用已校验）' : '本地确定性原文抽取'}`,
    ...(notes.fallback_reason ? [`- 回退原因：${notes.fallback_reason}`] : []),
    `- 状态：${notes.status || 'READY'}`,
    '',
  ]

  const chapters = Array.isArray(notes.chapters) ? notes.chapters : []
  const noEvidenceChapters = []
  for (const ch of chapters) {
    const start = formatTimecode(Number(ch.start_ms) || 0, {padHours: true})
    const end = formatTimecode(Number(ch.end_ms) || 0, {padHours: true})
    lines.push(`## ${ch.title || `第 ${ch.chapter_no} 章`}（${start}–${end} · r${ch.rev ?? 1}）`)
    lines.push(`- 本章生成模式：${ch.generation_mode === 'MODEL_GENERATED' ? '模型归纳' : '本地原文抽取'}${ch.fallback_reason ? ` · 已回退：${ch.fallback_reason}` : ''}`)
    lines.push('')
    if (ch.status === 'NO_EVIDENCE') {
      noEvidenceChapters.push(ch.chapter_no)
      lines.push('> 本章无可用讲解片段（NO_EVIDENCE）。')
      lines.push('')
      continue
    }
    if (Array.isArray(ch.key_points) && ch.key_points.length) {
      lines.push('### 核心要点')
      for (const pt of ch.key_points) {
        lines.push(`- ${pt.text}${citationList(pt.citations)}`)
      }
      lines.push('')
    }
    if (Array.isArray(ch.self_test) && ch.self_test.length) {
      lines.push('### 自测题')
      for (const q of ch.self_test) {
        lines.push(`- **问**：${q.question}${citationList(q.citations)}`)
        lines.push(`  - **参考要点**：${q.answer}`)
      }
      lines.push('')
    }
    if (Array.isArray(ch.mistakes) && ch.mistakes.length) {
      lines.push('### 易错提示')
      for (const m of ch.mistakes) {
        lines.push(`- ${m.text}${citationList(m.citations)}`)
      }
      lines.push('')
    }
  }

  lines.push('---')
  lines.push(`- 视频：${title}（v${notes.source_version ?? 1}）`)
  lines.push(`- 无讲解证据章节：${noEvidenceChapters.length ? noEvidenceChapters.map(n => `第 ${n} 章`).join('、') : '无'}`)
  lines.push('- 说明：覆盖完整仅表示当前版本讲解单元已全部纳入分章，不代表内容事实全部正确；请结合原片时间戳核对。')
  lines.push('')
  return lines.join('\n')
}

export function courseNotesFilename(notes, now = new Date()) {
  const base = String(notes?.video_title || notes?.video_id || 'course-notes')
    .replace(/[\\/:*?"<>|]+/g, '_')
    .slice(0, 48)
  const date = now.toISOString().slice(0, 10)
  return `${base}-课程笔记-${date}.md`
}
