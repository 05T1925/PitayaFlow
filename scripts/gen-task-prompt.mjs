#!/usr/bin/env node
/*
 * PF-PROMPT-01 A: keep the task prompt's field list in sync with the draft contract.
 *
 * The prompt file carries the hand-written rules; this script only owns the block between the
 * BEGIN/END markers, generated from `review_draft` in packages/contracts/s2-review-protocol.json.
 * `--check` fails when the contract changed and the prompt was not regenerated.
 *
 * Usage:
 *   node scripts/gen-task-prompt.mjs
 *   node scripts/gen-task-prompt.mjs --check
 */
import { readFileSync, writeFileSync } from 'node:fs'
import { normalizeSource } from '../packages/contracts/tool-catalog-snapshot.mjs'

const PROMPT = new URL('../packages/contracts/prompts/review-draft-v1.txt', import.meta.url)
const CONTRACT = new URL('../packages/contracts/s2-review-protocol.json', import.meta.url)
const BEGIN = '<!-- BEGIN GENERATED: review_draft -->'
const END = '<!-- END GENERATED: review_draft -->'

const kinds = { string: 'string', integer: 'integer（非负整数）', array: 'array', object: 'object', text: 'string（可为空）' }

function fieldLines(fields, prefix) {
  return Object.entries(fields).map(([name, kind]) => `- ${prefix}${name}：${kinds[kind] ?? kind}`)
}

export function assertPracticeCardFieldTypes(block, required) {
  const lines=new Set(block.split('\n'))
  for(const [name,kind] of Object.entries(required)) {
    const typed=`- practice_card.${name}：${kinds[kind] ?? kind}`
    if(![...lines].some(line=>line===typed||line.startsWith(`${typed}（`))) {
      throw new Error(`generated practice card field is missing its type: ${name}`)
    }
  }
}

export function renderBlock(contract) {
  const draft = contract.review_draft
  const derived = draft.derived_status
  const practiceCardLines=Object.entries(draft.practice_card_required).map(([name,kind])=>{
    const type=kinds[kind]??kind
    const note=name==='to_verify'?'（字符串数组，每条一句话说明待核查事实；是数组，不是单个字符串）':
      name==='practice_targets'?'（本题 gaps 的 0 基整数下标数组；是数组，不是单个整数）':''
    return `- practice_card.${name}：${type}${note}`
  })
  const practiceCardBlock=practiceCardLines.join('\n')
  assertPracticeCardFieldTypes(practiceCardBlock,draft.practice_card_required)
  const lines = ['顶层字段：', ...fieldLines(draft.required, ''),
    '- questions 不得为空（服务端强制）',
    ...(derived ? [`- questions[].status 由服务端从转写与 outline 派生（${derived.values.join('／')}），不得出现在草稿里（出现即被拒）`] : []),
    '', '`questions[]` 每个元素必须包含：', ...fieldLines(draft.question_required, ''),
    '', '`question_refs[]`／`answer_refs[]`／`unassigned_refs[]` 每个引用必须包含：', ...fieldLines(draft.reference_required, ''),
    '', '每题都必须给出 material_background、practice_card、revised_answer、quality_diagnosis 四个字段；没有材料可引用时 material_background 给 []，没有文字新版回答时 revised_answer 给空字符串。省略会被服务端按空值处理，但本次生成要求给出：',
    ...fieldLines(draft.source_fields, ''),
    ...(draft.covered_point_object ? [
      `- covered_points[] 推荐结构化对象（${Object.keys(draft.covered_point_object).join('、')}）：summary 概括要点（≤${draft.field_limits?.covered_point_summary?.max_chars ?? 300} 字）、segment_id 必须是本题 answer_refs 中的段 id、quote 为该段原话片段（≤${draft.field_limits?.covered_point_quote?.max_chars ?? 300} 字）；也兼容旧格式字符串「原回答提及：<原话片段>」`,
    ] : []),
    '- material_background[] 每项：material_id、revision、sha256、quote',
    ...practiceCardLines,
    `- practice_card.practice_kind 只能是：${Object.entries(draft.practice_kinds).map(([kind,label])=>`${kind}（${label}）`).join('／')}`,
    '- practice_card.not_repeat_of 必须是本题 question_refs 中的原问题 segment_id，不可指向别题或材料',
    ...qualityDiagnosisLines(draft),
    ...feedbackLines(draft)]
  return lines.join('\n')
}

function qualityDiagnosisLines(draft) {
  const shape = draft.quality_diagnosis_required
  if (!shape) return []
  const limits = draft.field_limits ?? {}
  const flags = (draft.quality_relevance_flags ?? []).join('／')
  const tiers = (draft.quality_diagnostic_tiers ?? []).join('／')
  const notes = {
    question_intent: `（必填非空，≤${limits.quality_question_intent?.max_chars ?? 300} 字，说明面试官考察意图）`,
    relevance_flag: `（只能是：${flags}）`,
    technical_risks: `（字符串数组，最多 ${limits.quality_technical_risks?.max_items ?? 5} 条，每条 ≤${limits.quality_technical_risks?.item_max_chars ?? 240} 字；无则给 []）`,
    star_gaps: `（字符串数组，最多 ${limits.quality_star_gaps?.max_items ?? 5} 条，每条 ≤${limits.quality_star_gaps?.item_max_chars ?? 240} 字；无则给 []）`,
    diagnostic_tier: `（只能是：${tiers}）`,
  }
  return [
    ...Object.entries(shape).map(([name, kind]) => `- quality_diagnosis.${name}：${kinds[kind] ?? kind}${notes[name] ?? ''}`),
    `- quality_diagnosis 只能包含上述 ${Object.keys(shape).length} 个字段，禁止增加 score 等额外键；服务端会自动追加只读 AI_SUGGESTION 标签与免责提示`,
  ]
}

// PF-MR2-05 B (D21): the conditional practice_feedback field, its shape and caps, from the contract.
function feedbackLines(draft) {
  const shape = draft.practice_feedback_required, conditional = draft.conditional_fields
  if (!shape || !conditional?.practice_feedback) return []
  const limit = name => draft.field_limits?.[`practice_feedback_${name}`] ?? {}
  const notes = {
    draft_revision: '（必须等于 practice_answers 里本题练习稿的 revision）',
    addressed_gaps: '（练习稿补上的缺口：本题 gaps 的 0 基整数下标数组）',
    remaining_gaps: '（练习稿仍未补上的缺口：本题 gaps 的 0 基整数下标数组）',
    unsupported: `（练习稿里在原回答和已选材料中都找不到依据的具体说法；最多 ${limit('unsupported').max_items} 条，每条不超过 ${limit('unsupported').item_max_chars} 字）`,
    note: `（不超过 ${limit('note').max_chars} 字）`,
  }
  return ['', `只有工具结果的 practice_answers 里有本题（question_id 等于本题 id）的练习稿时，才给本题加 practice_feedback：${kinds[conditional.practice_feedback] ?? conditional.practice_feedback}；没有练习稿的题不要出现这个字段：`,
    ...Object.entries(shape).map(([name, kind]) => `- practice_feedback.${name}：${kinds[kind] ?? kind}${notes[name] ?? ''}`),
    '- practice_feedback.addressed_gaps 与 remaining_gaps 不得重叠，合起来必须恰好是本题 gaps 的全部下标（每条缺口归类一次）；本题 gaps 为空时两者都给 []',
    `- practice_feedback 只能有这 ${Object.keys(shape).length} 个字段，不要加分数或等级`]
}

export function replaceBlock(source, block) {
  const start = source.indexOf(BEGIN)
  const end = source.indexOf(END)
  if (start < 0 || end < 0 || end < start) throw new Error('prompt markers missing or out of order')
  return `${source.slice(0, start + BEGIN.length)}\n${block}\n${source.slice(end)}`
}

const contract = JSON.parse(readFileSync(CONTRACT, 'utf8'))
// Compare with LF endings: the checked-out prompt follows the local line-ending setting while the
// generated block uses \n, and that difference is not a stale field list (same reason as the tool
// catalog snapshot and the protocol surface).
const current = normalizeSource(readFileSync(PROMPT, 'utf8'))
const expected = replaceBlock(current, renderBlock(contract))

if (process.argv.includes('--check')) {
  if (current !== expected) {
    console.error('FAIL: review-draft-v1.txt is stale; run node scripts/gen-task-prompt.mjs')
    process.exit(1)
  }
  console.log('PASS: task prompt field list matches s2-review-protocol.json')
} else {
  writeFileSync(PROMPT, expected)
  console.log('task prompt field list written')
}
