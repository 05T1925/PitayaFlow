import catalog from '../../../public/demo-media/catalog.json';

const videoRows = Array.isArray(catalog.videos) ? catalog.videos : [];
const videoAt = index => videoRows[index % Math.max(videoRows.length, 1)] || null;
const captionAt = (video, index = 0) => video?.captions?.[index % Math.max(video?.captions?.length || 1, 1)] || null;
const traceIds = ['demo-trace-companion-03', 'demo-trace-videoqa-04', 'demo-trace-review-01', 'demo-trace-audit-02'];

function videoCitation(video, index = 0) {
  const caption = captionAt(video, index);
  return {id: caption?.segment_id || video?.video_id || 'catalog-caption', video_id: video?.video_id || '', start_ms: Number(caption?.start_ms || 0), end_ms: Number(caption?.end_ms || caption?.start_ms || 0), text: caption?.text || video?.title || ''};
}

function interviewCitation(segmentId, startMs, endMs, text) {
  return {id: segmentId, media_id: 'demo-session-cache-01', start_ms: startMs, end_ms: endMs, text};
}

const scenarios = [
  ['跨视频学习指标对比', '比较三节作品的完播率、弹幕密度和复习卡完成度。', '我把三节作品按同一时间窗口归一化，引用绑定到各自的真实字幕片段。', 0, 'ok'],
  ['指定日期窗口弹幕统计与复用', '统计当前作品的弹幕数量，并复用上一轮时间窗。', '已复用上一轮已核验的时间窗，输出总量与高能时间段。', 1, 'ok'],
  ['评论主题聚类与原评论反馈溯源', '把评论聚成主题，并回到原评论查看反馈来源。', '主题聚类只整理观众观点，每个主题保留评论来源和时间码。', 2, 'blocked'],
  ['弹幕聚类与高能时间窗反馈溯源', '找出弹幕集中出现的时间窗，并查看对应提问。', '高能窗由该作品的弹幕密度计算得到，可跳回字幕核对。', 3, 'ok'],
  ['独立问题历史裁剪 NONE 模式省 Token 实证对比', '比较保留历史和 NONE 模式的输入规模差异。', 'NONE 模式只发送当前问题和必要证据，不复用旧结论。', 4, 'not_executed'],
  ['面试 Q1 缓存一致性逐题追问', '继续追问缓存一致性题的失效和降级边界。', '追问固定到 Q1 原声片段，并把回答草稿与证据配对保存。', 5, 'ok'],
  ['面试 Q2 热 Key 分布式治理追问', '围绕热 Key 探测与本地副本继续练习。', '当前证据只证明提到未来规划，未把规划改写成已上线经历。', 6, 'error'],
  ['面试 Q3 Redis 异步复制脑裂追问', '解释 Redis 异步复制脑裂时为什么会丢数据。', '原声问题和回答分别命中 seg-05 与 seg-06，未替换成慢查询话题。', 7, 'ok'],
  ['面试回答改写与改前改后引用配对', '把原回答改成六十秒版本，并保留改前改后证据。', '改写稿只引用已确认的原声事实，新增表述标成练习建议。', 8, 'ok'],
  ['工具熔断触发后同批次剩余未执行项', '查看熔断后同一批次哪些工具没有启动。', '剩余节点显示 NOT_EXECUTED，原因码为 CIRCUIT_OPEN。', 9, 'not_executed'],
  ['NOT_EXECUTED Trace 节点联动与熔断因果溯源', '从未执行节点回到触发熔断的故障节点。', '详情抽屉展示 blocked_by 触发源，可从节点跳到同一 Trace 的因果位置。', 10, 'blocked'],
  ['上一轮已验证工具结果零重调复用', '验证上一轮工具结果是否被重复调用。', '命中相同版本和时间窗后复用已验证结果，Trace 记录 cache hit。', 11, 'ok'],
  ['个人学习记忆建议与用户确认写入', '根据近期薄弱项给出一条记忆建议，等待确认后写入。', '建议先以草稿展示，用户确认后才写入个人记忆。', 12, 'ok'],
  ['无确切证据时的澄清引导与安全退化', '问题缺少作品和时间窗时应该如何继续。', '助手先询问缺少的上下文，无法确认时返回安全退化提示。', 13, 'error'],
];

function buildScenario([title, prompt, answer, index, toolStatus], scenarioIndex) {
  const video = videoAt(index);
  const caption = captionAt(video, scenarioIndex);
  const citation = scenarioIndex === 7
    ? interviewCitation('seg-05', 41067, 46812, 'Redis 异步复制在主节点发生网络分区产生脑裂时，已写入的数据为什么会丢失？')
    : videoCitation(video, scenarioIndex);
  const secondCitation = scenarioIndex === 7
    ? interviewCitation('seg-06', 47412, 52784, '嗯……这块具体参数我记不太清了，平时主要靠云厂商托管。')
    : (caption ? videoCitation(video, scenarioIndex + 1) : citation);
  const mediaBinding = scenarioIndex === 7 ? {video_id: null, media_id: 'demo-session-cache-01'} : {video_id: video?.video_id || null, media_id: null};
  return {
    session_id: 'demo-sess-s18-' + String(scenarioIndex + 1).padStart(2, '0'),
    title,
    ...mediaBinding,
    last_attempt_id: traceIds[scenarioIndex % traceIds.length],
    updated_at: '2026-12-28T' + String(8 + scenarioIndex).padStart(2, '0') + ':00:00Z',
    messages: [
      {id: 's18-' + (scenarioIndex + 1) + '-q', role: 'user', content: prompt, created_at: '2026-12-28T' + String(8 + scenarioIndex).padStart(2, '0') + ':00:00Z'},
      {id: 's18-' + (scenarioIndex + 1) + '-a', role: 'assistant', content: answer, attempt_id: traceIds[scenarioIndex % traceIds.length], intent: scenarioIndex === 7 ? 'INTERVIEW_COACH' : (scenarioIndex < 5 ? 'DANMU_METRICS' : 'COURSE_QA'), citations: [citation, secondCitation], tool_calls: [{name: 'evidence_lookup', status: toolStatus, duration_ms: 20 + scenarioIndex, summary: toolStatus === 'ok' ? '命中真实字幕片段' : '按 Trace 契约保留非成功终态'}], created_at: '2026-12-28T' + String(8 + scenarioIndex).padStart(2, '0') + ':00:04Z'},
    ],
  };
}

export const DEMO_ASSISTANT_THREADS = scenarios.map(buildScenario);
export default DEMO_ASSISTANT_THREADS;
