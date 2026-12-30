/**
 * 助手体验态 14 个场景回放数据。
 * 仅内联所引用的 14 条短片最小字幕元数据，不再静态打包整份 catalog.json。
 */
const traceIds = ['demo-trace-companion-03', 'demo-trace-videoqa-04', 'demo-trace-review-01', 'demo-trace-audit-02'];

const VIDEO_CITATION_REFS = [
  {
    video_id: 'demo-video-zgc-onramp',
    title: 'ZGC 延迟解除映射与 GC On-Ramp 实践（FOSDEM 25 原声）',
    primary: {segment_id: 'demo-video-zgc-onramp-cap-01', start_ms: 0, end_ms: 2000, text: '因为我们可以针对这块内存做一些非常巧妙的优化操作，'},
    secondary: {segment_id: 'demo-video-zgc-onramp-cap-02', start_ms: 3000, end_ms: 4000, text: '具体来说就在这片内存区域之上。'},
  },
  {
    video_id: 'demo-video-mysql84-booking',
    title: 'Booking.com 升级 MySQL 8.4 LTS 实战复盘（FOSDEM 25 原声）',
    primary: {segment_id: 'demo-video-mysql84-booking-cap-02', start_ms: 5440, end_ms: 10880, text: '或者有哪些地方不够顺手。目前官方有一个 OpenTelemetry 插件，但仅限企业版提供，'},
    secondary: {segment_id: 'demo-video-mysql84-booking-cap-03', start_ms: 10880, end_ms: 17600, text: '如果它能开放给正在大规模运行的社区版来用，那就太棒了。对于 8.4 升级目前还有些问号，'},
  },
  {
    video_id: 'demo-video-postgres-20y',
    title: 'PostgreSQL 二十年性能演进与 OLTP 基准方法（FOSDEM 25 原声）',
    primary: {segment_id: 'demo-video-postgres-20y-cap-03', start_ms: 10000, end_ms: 15000, text: '图上不同颜色的折线，每一种颜色代表一组固定的并发客户端数量，'},
    secondary: {segment_id: 'demo-video-postgres-20y-cap-04', start_ms: 15000, end_ms: 17000, text: '也就是始终保持相同的并发连接数。'},
  },
  {
    video_id: 'demo-video-go-swiss-maps',
    title: 'Go 运行时 Swiss Maps：开放寻址与闭哈希底层原理（FOSDEM 25 原声）',
    primary: {segment_id: 'demo-video-go-swiss-maps-cap-04', start_ms: 15600, end_ms: 22400, text: '而是直接把元素放进下一个空闲槽位里——当然严格来说我这里先做了点简化。'},
    secondary: {segment_id: 'demo-video-go-swiss-maps-cap-01', start_ms: 0, end_ms: 6320, text: '这种冲突处理方式叫做拉链法（open hashing），也是你在大学数据结构课里学过的经典技术，'},
  },
  {
    video_id: 'demo-video-ydb-distributed',
    title: 'YDB 存算分离架构：Compute/Storage 节点与 Share-Nothing 设计（FOSDEM 25 原声）',
    primary: {segment_id: 'demo-video-ydb-distributed-cap-01', start_ms: 0, end_ms: 6000, text: '系统包含负责实现数据库核心逻辑的计算节点，计算节点内部运行着各种 Tablet，'},
    secondary: {segment_id: 'demo-video-ydb-distributed-cap-02', start_ms: 7000, end_ms: 11000, text: '承担分布式事务、查询处理，甚至 gRPC 协议接入层的工作。'},
  },
  {
    video_id: 'demo-video-yugabyte-pg',
    title: 'YugabyteDB 如何复用 PostgreSQL 查询层构建分布式 SQL（FOSDEM 25 原声）',
    primary: {segment_id: 'demo-video-yugabyte-pg-cap-06', start_ms: 22000, end_ms: 23000, text: '再配合丰富的扩展生态。'},
    secondary: {segment_id: 'demo-video-yugabyte-pg-cap-01', start_ms: 0, end_ms: 4000, text: '此外还有 Foreign Data Wrapper（外部数据包装器），基本上可以连接到任意外部数据库。'},
  },
  {
    video_id: 'demo-video-vitess-k8s',
    title: '大规模 MySQL 迁入 Vitess K8s 集群的高可用架构（FOSDEM 25 原声）',
    primary: {segment_id: 'demo-video-vitess-k8s-cap-03', start_ms: 13520, end_ms: 18800, text: '我们引入了 Orchestrator 作为集群拓扑管理器，它会持续盯紧集群里的每一个实例，'},
    secondary: {segment_id: 'demo-video-vitess-k8s-cap-04', start_ms: 18880, end_ms: 23520, text: '对所有正在运行的节点执行不间断健康检查与故障探测。'},
  },
  {
    video_id: 'demo-video-spegel-p2p',
    title: 'Kubernetes 节点 P2P 镜像缓存 Spegel：破解镜像拉取瓶颈（FOSDEM 25 原声）',
    primary: {segment_id: 'demo-video-spegel-p2p-cap-08', start_ms: 16000, end_ms: 18000, text: '统统搬运同步到内部仓库里存放。'},
    secondary: {segment_id: 'demo-video-spegel-p2p-cap-09', start_ms: 18000, end_ms: 19000, text: '这样确实更安全可控，'},
  },
  {
    video_id: 'demo-video-firefox-llm-review',
    title: 'Firefox 团队用 LLM 辅助代码审查：增强人而非取代人（FOSDEM 25 原声）',
    primary: {segment_id: 'demo-video-firefox-llm-review-cap-01', start_ms: 0, end_ms: 7440, text: '所以我们最初的定位并不是去全自动替代代码审查，甚至也不是单纯为了让审查变得更快。'},
    secondary: {segment_id: 'demo-video-firefox-llm-review-cap-02', start_ms: 8080, end_ms: 14880, text: '我们的真正目标，是在代码审查环节里发现更多隐藏缺陷、切实提升代码质量，'},
  },
  {
    video_id: 'demo-video-mysql-vector-ai',
    title: 'MySQL 向量相似度检索与 RAG 上下文组装实战（FOSDEM 25 原声）',
    primary: {segment_id: 'demo-video-mysql-vector-ai-cap-05', start_ms: 18000, end_ms: 23000, text: '而这些上下文正是你刚刚通过向量搜索、也就是相似度检索召回出来的结果。'},
    secondary: {segment_id: 'demo-video-mysql-vector-ai-cap-01', start_ms: 0, end_ms: 5000, text: '因此你不会把用户的原始提问直接裸丢给大语言模型，'},
  },
  {
    video_id: 'demo-video-local-ai-stack',
    title: '全栈本地 AI 工程：模型权重加载与存储到内存数据流（FOSDEM 25 原声）',
    primary: {segment_id: 'demo-video-local-ai-stack-cap-01', start_ms: 0, end_ms: 5000, text: '我们先来看这段负责从持久化存储中读取模型权重的函数代码，'},
    secondary: {segment_id: 'demo-video-local-ai-stack-cap-02', start_ms: 5000, end_ms: 10000, text: '底层介质可能是机械硬盘（HDD）或固态硬盘（SSD），这里我还需要拉取另一个模型。'},
  },
  {
    video_id: 'demo-video-databases-ai',
    title: 'AI 一线战壕里的数据库选型：何时用数据库、何时用 AI（FOSDEM 25 原声）',
    primary: {segment_id: 'demo-video-databases-ai-cap-03', start_ms: 9000, end_ms: 11000, text: '你必须沉到底层根源去看清楚，'},
    secondary: {segment_id: 'demo-video-databases-ai-cap-04', start_ms: 11000, end_ms: 13000, text: '背后到底发生了什么。'},
  },
  {
    video_id: 'demo-video-browsers-load-web',
    title: '浏览器究竟如何加载网页？Chrome Tight Mode 资源调度揭秘（FOSDEM 25 原声）',
    primary: {segment_id: 'demo-video-browsers-load-web-cap-03', start_ms: 10320, end_ms: 13040, text: 'Safari 和 Firefox 各自的差异化实现。'},
    secondary: {segment_id: 'demo-video-browsers-load-web-cap-04', start_ms: 13040, end_ms: 19000, text: '说回 Chrome，很长一段时间里，外界唯一能查到的公开资料，就只有 Google 那份文档里的这短短四行说明，'},
  },
  {
    video_id: 'demo-video-loaf-api',
    title: '深入 Long Animation Frames (LoAF) API：定位超 50ms 卡顿长帧（FOSDEM 25 原声）',
    primary: {segment_id: 'demo-video-loaf-api-cap-04', start_ms: 18000, end_ms: 20400, text: '如果换算成大家熟悉的浏览器 DevTools 性能面板视角，你可以这样来理解它：'},
    secondary: {segment_id: 'demo-video-loaf-api-cap-05', start_ms: 20400, end_ms: 24080, text: '从一帧开始启动、进入 HTML 解析的这一刻算起……'},
  },
];

function videoCitation(ref, caption) {
  return {
    id: caption?.segment_id || ref?.video_id || 'catalog-caption',
    video_id: ref?.video_id || '',
    start_ms: Number(caption?.start_ms || 0),
    end_ms: Number(caption?.end_ms || caption?.start_ms || 0),
    text: caption?.text || ref?.title || '',
  };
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
  const ref = VIDEO_CITATION_REFS[index % VIDEO_CITATION_REFS.length] || null;
  const citation = scenarioIndex === 7
    ? interviewCitation('seg-05', 41067, 46812, 'Redis 异步复制在主节点发生网络分区产生脑裂时，已写入的数据为什么会丢失？')
    : videoCitation(ref, ref?.primary);
  const secondCitation = scenarioIndex === 7
    ? interviewCitation('seg-06', 47412, 52784, '嗯……这块具体参数我记不太清了，平时主要靠云厂商托管。')
    : videoCitation(ref, ref?.secondary || ref?.primary);
  const mediaBinding = scenarioIndex === 7
    ? {video_id: null, media_id: 'demo-session-cache-01'}
    : {video_id: ref?.video_id || null, media_id: null};
  return {
    session_id: 'demo-sess-s18-' + String(scenarioIndex + 1).padStart(2, '0'),
    title,
    ...mediaBinding,
    last_attempt_id: traceIds[scenarioIndex % traceIds.length],
    updated_at: '2026-12-28T' + String(8 + scenarioIndex).padStart(2, '0') + ':00:00Z',
    messages: [
      {id: 's18-' + (scenarioIndex + 1) + '-q', role: 'user', content: prompt, created_at: '2026-12-28T' + String(8 + scenarioIndex).padStart(2, '0') + ':00:00Z'},
      {
        id: 's18-' + (scenarioIndex + 1) + '-a',
        role: 'assistant',
        content: answer,
        attempt_id: traceIds[scenarioIndex % traceIds.length],
        intent: scenarioIndex === 7 ? 'INTERVIEW_COACH' : (scenarioIndex < 5 ? 'DANMU_METRICS' : 'COURSE_QA'),
        citations: [citation, secondCitation],
        tool_calls: [{name: 'evidence_lookup', status: toolStatus, duration_ms: 20 + scenarioIndex, summary: toolStatus === 'ok' ? '命中真实字幕片段' : '按 Trace 契约保留非成功终态'}],
        created_at: '2026-12-28T' + String(8 + scenarioIndex).padStart(2, '0') + ':00:04Z',
      },
    ],
  };
}

export const DEMO_ASSISTANT_THREADS = scenarios.map(buildScenario);
export default DEMO_ASSISTANT_THREADS;
