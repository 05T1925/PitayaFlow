const MODES = ['AUTO', 'GENERAL', 'STUDY', 'AUDIT', 'CREATOR'];

export function resolveAnalysisMode(goal = '', requestedMode = 'AUTO') {
  const explicit = MODES.includes(String(requestedMode).toUpperCase()) ? String(requestedMode).toUpperCase() : 'AUTO';
  if (explicit !== 'AUTO') return {requested_mode: explicit, resolved_mode: explicit, route_reason: '用户显式选择分析模式'};
  const text = String(goal);
  if (/学习|复习|自测|练习/.test(text)) return {requested_mode: 'AUTO', resolved_mode: 'STUDY', route_reason: '目标包含学习或自测意图'};
  if (/审校|核验|事实|冲突|风险/.test(text)) return {requested_mode: 'AUTO', resolved_mode: 'AUDIT', route_reason: '目标包含事实核验或风险审校意图'};
  if (/创作|脚本|分镜|标题/.test(text)) return {requested_mode: 'AUTO', resolved_mode: 'CREATOR', route_reason: '目标包含内容创作意图'};
  return {requested_mode: 'AUTO', resolved_mode: 'GENERAL', route_reason: '未命中特定意图，使用通用分析'};
}

export function buildDemoAgentRun({goal = '总结这段视频的关键技术点', mode = 'AUTO', segments = []} = {}) {
  const route = resolveAnalysisMode(goal, mode);
  const source = (Array.isArray(segments) && segments.length ? segments : [{segment_id: 'demo-analysis-seg-01', start_ms: 12000, end_ms: 24000, text: '示例证据片段', source_type: 'ASR'}]).slice(0, 4);
  const references = source.map(segment => ({
    segment_id: segment.segment_id,
    start_ms: Number(segment.start_ms) || 0,
    end_ms: Number(segment.end_ms) || Number(segment.start_ms) + 1000,
    text: segment.text || '暂无原文',
    source_type: segment.source_type === 'MANUAL_NARRATION' ? 'MANUAL_NARRATION' : 'ASR',
  }));
  const planner = { role: 'PLANNER', round: 0, ai_advisory: true, title: '拆解分析目标', subtasks: ['锁定原文证据时间窗', '按模式整理输出栏目', '把未覆盖窗口交给补检'], required_sections: ['结论', '证据引用', '边界与待核对项'] };
  const executor = { role: 'EXECUTOR', round: 0, ai_advisory: true, title: '生成结构化初稿', sections: references.map((item, index) => ({ id: `section-${index + 1}`, title: `${route.resolved_mode} 证据 ${index + 1}`, text: item.text, timestamp_ms: item.start_ms, citations: [item] })) };
  const missing = references.length > 1 ? [{start_ms: references[0].start_ms + 100, end_ms: references[0].end_ms - 100, reason: '需要确认完整句边界'}] : [];
  const critic0 = { role: 'CRITIC', round: 0, ai_advisory: true, title: 'Round 0 · 初稿核验', status: missing.length ? 'NEEDS补检' : 'PASS', missing_windows: missing, checks: ['时间窗覆盖', '来源类型', '引用完整性'] };
  const executor1 = { role: 'EXECUTOR', round: 1, ai_advisory: true, title: 'Round 1 · 定向补检', sections: references.map(item => ({ ...item, verified: true, citations: [item] })) };
  const critic1 = { role: 'CRITIC', round: 1, ai_advisory: true, title: 'Round 1 · 闭环核验', status: 'PASS', missing_windows: [], checks: ['补检窗口已覆盖', '引用可回听', '输出边界已标注'] };
  return {
    run_id: `demo-analysis-${Date.now()}`,
    requested_mode: route.requested_mode,
    resolved_mode: route.resolved_mode,
    route_reason: route.route_reason,
    status: 'SUCCEEDED',
    total_rounds: 2,
    verified_claim_count: references.length,
    total_claim_count: references.length,
    unverified_claim_count: 0,
    ai_advisory: true,
    rounds: [planner, executor, critic0, executor1, critic1],
    final_report: {title: '两轮闭环分析报告', summary: `围绕“${goal}”完成证据绑定与补检。`, sections: executor1.sections, citations: references},
  };
}

export function normalizeAgentRun(raw = {}, fallback = {}) {
  return {
    ...raw,
    requested_mode: raw.requested_mode || fallback.mode || 'AUTO',
    resolved_mode: raw.resolved_mode || raw.mode || fallback.mode || 'GENERAL',
    route_reason: raw.route_reason || raw.reason || '服务端未提供路由说明',
    status: raw.status || 'SUCCEEDED',
    total_rounds: Number(raw.total_rounds ?? raw.totalRounds ?? 2),
    verified_claim_count: Number(raw.verified_claim_count ?? raw.verifiedClaimCount ?? 0),
    total_claim_count: Number(raw.total_claim_count ?? raw.totalClaimCount ?? 0),
    unverified_claim_count: Number(raw.unverified_claim_count ?? raw.unverifiedClaimCount ?? 0),
    ai_advisory: raw.ai_advisory !== false,
    rounds: Array.isArray(raw.rounds) ? raw.rounds : [],
    final_report: raw.final_report || raw.finalReport || null,
  };
}
