import {formatStamp} from '../../lib/format.js';
import {originLabel} from '../../lib/narration.js';

const LABELS = {
  summary: '内容摘要', chapters: '章节线索', takeaways: '重点摘录', evidence: '原文证据',
  objectives: '学习目标', concepts: '核心概念', pitfalls: '易错点', quiz: '自测题', anchors: '回顾片段',
  claims: '论断', grounding: '引用核对', conflicts: '风险提示', verdict: '核验结论',
  hook: '开场片段', density: '节奏', audience: '观众视角', actions: '编辑建议',
};

const STATUS = {
  READY: '已生成', SUCCEEDED: '已完成', PARTIAL: '部分完成，仍需核对', STALE: '证据已过期，请重新生成',
  RUNNING: '运行中', FAILED: '生成失败', CANCELLED: '已取消',
};

export function reportStatus(value) {
  return STATUS[value] || value || '状态待确认';
}

function timestamp(value) {
  return Number.isFinite(value) && value >= 0 ? value : null;
}

// Mode reports persist groups. Demo reports use flat lists and never come from the server.
export function reportRows(report) {
  if (!report) return [];
  const groups = report.sections ?? report.conflicts ?? report.highlights;
  const entries = Array.isArray(groups) ? [['demo', groups]] : Object.entries(groups || {});
  return entries.flatMap(([group, items]) => !Array.isArray(items) ? [] : items.flatMap((item, index) => {
    if (!item || typeof item !== 'object') return [];
    const body = item.content ?? item;
    const evidence = item.evidence || {};
    const label = LABELS[item.label] || LABELS[group] || item.title || item.assertion || item.hook || group;
    const text = typeof body === 'string' ? body : [
      body.question, body.check_item, body.quote, body.risk, body.evidence, body.verdict, body.script,
      body.beat, body.note, body.action, body.text, body.title_option, body.reason_code,
    ].filter(value => typeof value === 'string' && value).join(' · ');
    const answer = body.reference_points ?? body.answer;
    if (!text) return [];
    return [{
      id: group + '-' + index, label, text, answer: typeof answer === 'string' ? answer : null,
      at: timestamp(evidence.start_ms ?? body.timestamp_ms ?? item.timestamp_ms),
      end: timestamp(evidence.end_ms), unit: evidence.unit_id,
      source: evidence.source_kind ? originLabel({origin: evidence.source_kind}) : '',
    }];
  }));
}

export function reportMarkdown(report, rows) {
  const lines = ['# ' + report.title, '', report.summary || '', reportStatus(report.status)];
  if (Number.isInteger(report.source_version)) lines.push('视频版本 ' + report.source_version + ' · 证据修订 ' + (report.evidence_revision ?? '待确认'));
  if (report.feedback) lines.push('修订目标（不作证据） ' + report.feedback);
  for (const row of rows) {
    lines.push('', '## ' + row.label, row.text);
    if (row.answer) lines.push('参考答案 ' + row.answer);
    const range = row.at === null ? '' : formatStamp(row.at) + (row.end === null ? '' : '–' + formatStamp(row.end));
    if (range || row.source) lines.push([range, row.source, row.unit].filter(Boolean).join(' · '));
  }
  return lines.join('\n');
}

export function runRows(run) {
  return (run?.rounds || []).flatMap(round => {
    if (round.role) return [round];
    const rows = [];
    const number = round.round_no;
    if (round.plan) rows.push({role: 'PLANNER', round: number, title: '分析计划', subtasks: round.plan.subtasks});
    if (round.executor_output?.sections) {
      const sections = round.executor_output.sections.map(item => ({
        title: item.content, timestamp_ms: timestamp(item.evidence?.start_ms),
        source_type: item.evidence?.source_kind, id: item.section,
      }));
      rows.push({role: 'EXECUTOR', round: number, title: '原文摘录', sections});
    }
    const critic = round.critic_verdict;
    rows.push({role: 'CRITIC', round: number, title: '核对结果', duration_ms: round.duration_ms,
      status: critic?.accepted === true ? 'PASS' : critic?.direction || '待核对',
      missing_windows: round.missing_windows, new_evidence_count: critic?.new_evidence_count});
    return rows;
  });
}
