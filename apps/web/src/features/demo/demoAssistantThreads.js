// Lazy-loaded personal assistant playback pack. Every citation is a local,
// deterministic reference so demo mode never needs a network request.
const scenarios = [
  ['跨视频学习指标对比', '比较三节课程的完播率、弹幕密度和复习卡完成度。', '我把三节课程按同一时间窗口归一化，结论绑定到各自的指标快照。', 'demo-trace-companion-03'],
  ['指定日期窗口弹幕统计与复用', '统计指定日期窗口内的弹幕数量，并复用上一轮的时间窗。', '已复用上一轮的日期边界，输出总量、提问占比和最热时间段。', 'demo-trace-companion-03'],
  ['评论主题聚类与原评论反馈溯源', '把评论聚成主题，并回到每个原评论查看反馈来源。', '主题聚类只整理观众观点，每个主题都保留原评论引用和时间码。', 'demo-trace-videoqa-04'],
  ['弹幕聚类与高能时间窗反馈溯源', '找出弹幕集中出现的时间窗，并查看对应的提问。', '高能窗由弹幕密度计算得到，结论可跳回播放器逐条核对。', 'demo-trace-companion-03'],
  ['独立问题历史裁剪 NONE 模式省 Token 实证对比', '比较保留历史和 NONE 模式的输入规模差异。', 'NONE 模式只发送当前问题和必要证据，输入规模下降但不会复用旧结论。', 'demo-trace-companion-03'],
  ['面试 Q1 缓存一致性逐题追问', '继续追问缓存一致性题的失效和降级边界。', '追问固定到 Q1 的原声片段，并把回答草稿与原始证据配对保存。', 'demo-trace-review-01'],
  ['面试 Q2 分布式锁与脑裂逐题追问', '围绕分布式锁续期和脑裂止损继续练习。', '当前证据只证明已提到互斥锁，续期参数仍标为待核对。', 'demo-trace-audit-02'],
  ['面试 Q3 慢 SQL 与索引下推逐题追问', '用一个慢 SQL 场景练习索引下推的回答结构。', '先列执行计划，再说明索引覆盖范围和回表成本，时间码指向原题。', 'demo-trace-review-01'],
  ['面试回答改写与改前改后引用配对', '把原回答改成六十秒版本，并保留改前改后证据。', '改写稿只引用原声中已确认的事实，新增表述全部标记为练习建议。', 'demo-trace-audit-02'],
  ['工具熔断触发后同批次剩余未执行项', '查看熔断后同一批次哪些工具没有启动。', '剩余节点显示 NOT_EXECUTED，原因码为 CIRCUIT_OPEN，未执行项没有伪造结果。', 'demo-trace-review-01'],
  ['NOT_EXECUTED Trace 节点联动与熔断因果溯源', '从未执行节点回到触发熔断的故障节点。', '详情抽屉展示 blocked_by 触发源，可从节点跳到同一 Trace 的因果位置。', 'demo-trace-review-01'],
  ['上一轮已验证工具结果零重调复用', '验证上一轮已经核验的工具结果是否被重复调用。', '命中相同版本和时间窗后直接复用已验证结果，Trace 记录 cache hit。', 'demo-trace-companion-03'],
  ['个人学习记忆建议与用户确认写入', '根据近期薄弱项给出一条记忆建议，等待确认后写入。', '建议先以草稿展示，用户确认后才写入个人记忆，并显示版本号。', 'demo-trace-videoqa-04'],
  ['无确切证据时的澄清引导与安全退化', '问题缺少视频和时间窗时应该如何继续。', '助手先询问缺少的上下文，无法确认时返回安全退化提示，不猜测事实。', 'demo-trace-videoqa-04'],
];

export const DEMO_ASSISTANT_THREADS = scenarios.map(([title, prompt, answer, traceId], index) => ({
  session_id: `demo-sess-s17-${String(index + 1).padStart(2, '0')}`,
  title,
  video_id: index % 2 === 0 ? 'demo-video-agent-eval' : 'demo-video-raft',
  last_attempt_id: traceId,
  updated_at: `2026-12-28T${String(8 + index).padStart(2, '0')}:00:00Z`,
  messages: [
    { id: `s17-${index + 1}-q`, role: 'user', content: prompt, created_at: `2026-12-28T${String(8 + index).padStart(2, '0')}:00:00Z` },
    {
      id: `s17-${index + 1}-a`,
      role: 'assistant',
      content: answer,
      attempt_id: traceId,
      intent: index < 5 ? 'DANMU_METRICS' : 'INTERVIEW_COACH',
      citations: [{ id: `s17-citation-${index + 1}`, start_ms: 12000 + index * 1800, text: `本地证据片段 ${index + 1}` }],
      tool_calls: [{ name: index % 3 === 0 ? 'query_danmu_metrics' : 'evidence_lookup', status: 'ok', duration_ms: 42 + index }],
      created_at: `2026-12-28T${String(8 + index).padStart(2, '0')}:00:04Z`,
    },
  ],
}));

export default DEMO_ASSISTANT_THREADS;
