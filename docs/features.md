# 产品功能说明

> 架构与边界见 [architecture.md](architecture.md)，快速启动与验证见 [runtime-readiness.md](runtime-readiness.md)，最新 S21 长片热点配对基准与 26 部长片语料报告见 `evals/reports/s21-long-media-benchmark-2026-12-29.json` 与 `evals/reports/s21-media-corpus-2026-12-29.json`（S11–S20 历史基准报告同目录留存）。

## 1. 双轨面试复盘闭环

- **6 格式私有音视频入库与 160 MiB 锁外防篡改/可接管分片续传**：支持 `WAV / MP4 / MP3 / WebM / FLAC / OGG` 直传（≤32 MiB）及 5 MiB 分片断点续传（上限 **160 MiB**，支持本地或 MinIO 无状态暂存、`ffprobe` 媒体探测、释放行锁后的锁外摘要防篡改核验与 V51 `merge_lease_until` + 单调 `fence_token` 崩溃抢占接管合并），支持 `206 Partial Content` 精确 MIME 播放、Bearer SSE 实时句段流（带 `visibilitychange`/离线暂停与 `Last-Event-ID` 续读）与不可变版本修订；跨用户访问严格返回 `HTTP 404`。
- **自动预标与一键草稿题界**：`GET /api/v1/media/{mediaId}/review/draft-outline` 基于说话人标识与提问规则预览自动预标（显式标注 `AUTO_PRELABEL`），`POST /outline/auto-confirm` 一键保存草稿题界，将逐句手工划题简化为单次确认。
- **双轨复盘报告（`question-review-18`）与表达节奏雷达**：
  - 轨 A 呈现原问题/原回答时间码跳播、服务端确定性五态、锚定 `segment_id` 的结构化 `covered_points`、零模型消耗的**表达节奏与本人跨场薄弱点雷达及确定性学习计划**（`/speech-flow`、`/analytics/weakness-radar`、`/analytics/study-plan`：含响应延迟 P50/P95、`>200ms` 抢话重叠、逐轮节奏曲线、确定性 STAR 线索与纵向趋势 `trend_series`）、所选背景材料引用与 7 节纯文本导出；
  - 轨 B 呈现显式标注 `AI_SUGGESTION` 的质量诊断卡（考察意图、答偏提示、技术风险、STAR 缺口与分档，单源协议含 `## 不可信数据` 注入隔离）与接入精准记忆召回的单题 4 轮模拟追问教练；
  - 支持单题练习稿持久化编辑、零打分 LCS Diff、V37 单题增量复用预览与执行。
- **面试缺口 → 公开课学习飞轮**：将复盘缺口经共享 `LexicalTokenizer` + BM25 / `FULLTEXT ngram` 匹配至已发布公开课讲解时间段，一键沉淀 `INTERVIEW_GAP` 私有学习卡并支持间隔复习与双向跳转。

## 2. 10 阶段真流式多会话个人助手与宿主守卫记忆 2.0

- **全页工作台（`/assistant`）+ 影院原地可展开伴随卡片双入口**：Flyway **V46–V51** 支持多会话持久化 CRUD、会话搜索、行内重命名、二次确认删除、底部上下文课程选择器、`AbortController` 停止生成、`/` 6 条斜杠命令、可点击澄清选项与 14 组独立懒加载全场景演示回放；播放页助手卡片 `↗` 按钮直达全页工作台。
- **真上游 SSE 流式编排、虚拟线程三路并行、三档按需历史与止损摘要（`POST /api/v1/companion/chat/stream`）**：依次流式下发 `stage / retrieval / delta / done` 实时事件（TTFE `7.01 ms`）；内置 `PreparationCoordinator` 在 Java 21 虚拟线程并行执行 Intent / Mood / Clarification（Mood 独立 120ms 超时降级 `UNKNOWN` 不阻塞主链）、**`HistorySelectionPolicy` 三档按需历史（`NONE / TOPIC / EXACT_TURNS`，`NONE` 同步清空旧滚动摘要与引用，独立技术新主题零污染、省略主语相对时间追问精准命中）**、**`next_turn_seq` 锁行成对原子序号与缺号/半轮止损滚动摘要**、Cancel-Before-Commit 取消守卫、`StablePrefix` vs `DynamicTail` 稳定前缀（10 轮 0 漂移）与视频换版/撤回 `FOLLOWUP_REUSE` 守卫；内置 Prompt Injection 拦截、相对时间窗不误复用与弹幕观点隔离（`AUDIENCE_OPINION_NOT_FACT`）；**160 题双语言评测基准（Python 160/160 + 真实 Java 100/100）** 纳入 CI 硬门禁。
- **宿主守卫个人记忆 2.0（`/api/v1/memory`）**：管理 `GOAL / PREFERENCE / WEAKNESS / BACKGROUND` 四类个人记忆，模型无写/删记忆工具；每次召回（含 `recallGuarded`）均经 SQL 强制复核 `owner_id + ACTIVE + 精确 version + u.memory_enabled=1 + 未过期` 并递增 `recall_count / last_recalled_at`（异常 fail-closed 返回空集）；支持 Keyset 游标分页（`cursor_id` 无重无漏）、`RecallManifest`、冲突检测、变更审计、只读 `memory_suggestions`、**全局记忆开关（`PATCH /api/v1/memory/settings`）**、`PINNED` 置顶优先级与「从面试薄弱点一键采纳导入」。

## 3. Trace Studio 2.0 执行追踪台

- **全链运行追踪、A/B 对比、投递语义与近 30 天聚合（`/traces` 与 `/traces/:attemptId`）**：查看本人有权访问的 Agent 运行与个人助手执行追踪，支持场景/异常/`BLOCKED` 筛选、Span 类型筛选、**`/api/v1/traces/compare` A/B 双 Trace 对比（`15.9 ms`）**、**`/api/v1/traces/analytics` 近 30 天 P50/P95 聚合**、临界路径瓶颈高亮条、脱敏 JSON 检视与「复制诊断摘要」、Trace ID 直达定位与离线 JSON/JSONL 导入导出；健康摘要按 `pf.mq.enabled` 精准区分 `LOCAL_POLLING`、`ROCKETMQ_OUTBOX` 及恢复兜底消费计数（`recovery_consumed_count`），详情额外提供轻量只读 `delivery_path`（区分 `BROKER_ACK`/`BROKER_PENDING`/`RECOVERY_CONSUMED`/`LOCAL_CONSUMED`/`LOCAL_QUEUED`/`DEAD_LETTERED`/`DIRECT`）与嵌套 `lifecycle_envelope`（`prepared` / `execution` / `evidence_completion` / `usage`）。
- **5 态拖拽 DAG + `NOT_EXECUTED` 机器契约 + 双甜甜圈与热写零原文 Span**：支持「执行顺序 / 父子关系」切换、鼠标拖拽平移/滚轮缩放、5 态节点（`ok / error / skipped / blocked / cached`）与同批次熔断/预算耗尽后未启动工具的 **`NOT_EXECUTED`（携带 `blocked_by` 因果引用）** 并与甘特时间轴双向联动高亮；配备按 `bytes` 绘弧双甜甜圈、Token 堆叠条、模型配置卡与 Call Ledger；热写缓存首访 `5.13ms` / P50 `4.56ms`，原话与密钥零落盘，未上报列保持真实 SQL `NULL`。

## 4. 120 分钟课程精读、多模态视觉关键帧与证据问答

- **公开音视频投稿、120 分钟断点 ASR、WebVTT 字幕批导与 120 帧分层抽帧（V53–V58）**：创作者支持独立公开草稿分片续传，可投稿最长 **120 分钟** MP4 视频（含无声/零讲解片，默认封面抽帧上限提升至 `1280px` 且小片不放大）或独立原生 **MP3 音频**（保留标签与封面，独立于私有面试录音）；支持基于 `pf_pipeline_checkpoint`（V43）的 20 分钟重叠窗分段转写断点续跑（失败保留 24h 已确认窗口供重提验签复用、单遍下载哈希校验与流式语音回包解析）、草稿作者经 `POST /api/v1/videos/{id}/captions/import` 批量导入同源 WebVTT 字幕（单事务 200 行 `batchUpdate`）、`/captions/page` keyset 游标分页与显式 UTF-8 `Content-Type`/`nosniff` 的流式 `captions.vtt`/`.srt` 导出（超 20,000 条显式拒绝，作品撤回同步返回 404）；公开作品撤回或换源升级后关联旧任务接口自动屏蔽原回答/引用与线程 ID（`VIDEO_WITHDRAWN` / `VIDEO_VERSION_CHANGED`）、禁止对应死信重放，并在撤回提交后按源版本经 Redis Pub/Sub 主动关闭跨实例旧版弹幕 SSE（绝不误杀新发布版本房间）；视觉抽帧对 10 分钟以上长片按时长分层扩至 **120 帧硬上限**、保留尾部真实锚帧、总 deadline 超时降级 `PARTIAL` 并分账 `real_frames` 与 `synthetic_fill_frames`（21 分钟真实最大空档 `1,140 s → 28.0 s`）；课程证据问答支持全片或最长 **5 分钟「指定时段」聚焦模式**（全片可引用片段超 32,768 条或 4 MiB 时提示缩小范围），支持有界中英文技术词跨语言检索与分句级主体/动作/对象/极性/数量核验，页面分别提示 `uncited_sentence_dropped` 与 `unsupported_sentence_dropped` 删句计数，并保留“跨语言改写与计数量词仍可能误判、点击引用回看原话”的诚实提示。
- **全站双语检索、V47 私有面试 ngram 与隐私安全热搜**：MySQL 8.4 原生 `FULLTEXT ngram` 覆盖公开视频、讲解片段与 **V47 私有面试转写（`ft_pf_transcript_segment_text`，200 段 P50 `6.20ms`）**，支持空聚焦历史+热搜榜（Redis ZSET，仅计公开命中、私有面试独有词严禁入榜）、`/search/suggest` 联想与键盘上下导航；多轮视频问答支持可选 BM25 + 向量 RRF 混合召回。
- **分章课程笔记（含思维导图视图）与学习卡**：默认本地确定性抽取（`EXTRACTIVE_LOCAL`），支持按需开启受控模型模式（`MODEL_GENERATED`，经 8 项引文硬门与多单元 L1 矛盾过滤校验且失败无损回退）；支持列表/时间戳思维导图切换、单章修订、Markdown 导出与「今日待复习」间隔复习队列。
- **证据核验流水线**：L1 确定性规则快速门（**`evidence-rules-3`**，边界对抗 **`92/92 = 100%`**，72 题 v1 语义集 **`97.22%`**，120 题多场景 v2 集 **`98.33%`**，Java/Python 100% 同源）+ 默认关闭的可选 L2 受控语义核验。

## 5. 经典影院级学习社区、跨节点弹幕与四合一创作者中心

- **高密度发现广场与顶栏闭环（`/` & `/community`）**：亮/暗四层中性灰阶双主题（WCAG AA ≥4.5:1）、全景顶图、三区导航、全站热搜 Top 500 条、20 门演示课零重复、**V48 零 `filesort` `beforeMetric` 复合游标翻页**、URL Query 双向同步与一键重置、Top 10「本周高能学习榜」、热搜联想搜索框、站内通知铃铛与动态/收藏/历史弹层；热点接口经分层缓存三防与 Redis 断连无感降级保护。
- **影院播放页、30 部完整长片演示、访客冷启动首屏优化与长短流隔离（`/watch/:videoId` & `/workbench`）**：支持同视频 `?t=` 平滑跳播与精确时间点分享链接；打开公开观看链接时并行加载作品详情与播放器组件，访客单来源直达时精简首屏并延后至首次登录再注册私有媒体 Service Worker，时长修正复用同一来源字幕轨，长课时间锚点分页加载；后端播放按实际响应长度分流至短请求池（8 线程）与长流池（16 线程）避免慢长流阻塞小段 Range 拖动与元数据探测，公开 `play` / `playback` 另支持可选身份 `HEAD`；内建 **30 部 13.9 小时开放许可完整长片演示（26 组视频雪碧图与 26 张 `960×540` 独立高清海报 + 出版方多源直链流式播放 + 失败回退短片 + 同源 WebVTT 字幕 + 可搜索逐字稿 + 60 桶高能曲线 + seek 状态机 + 长评折叠 + 音频 Media Session）**与 8 部特色短片；写路径采用 **原子 `recordPlay`、直发/删弹幕原子增量计数（配 `reconcileDanmuCount` 显式对账）、发评论提交后同步统计消除 AB-BA 死锁**及单事务真批弹幕入队；热点读路径接入版本化 Redis 7.4 读穿缓存及 Redis Pub/Sub 跨节点 SSE。
- **四合一创作者中心（`/creator`）与 7 栏目 UP 主空间（`/space/:userId`）**：创作者中心支持「数据概览」KPI 与 **V48 7 日可切换趋势柱状图（`daily_trend`）**、多 P 合集新建/删除、评论值守、Trace Studio 2.0 与 RBAC/邀请码/**Outbox 死信原子重放台**；UP 主空间支持在线编辑简介与 **V48 自定义收藏夹增删与筛选**。

## 6. Chrome MV3 全站 `<video>` 三标签伴随侧边栏

- 最小权限声明（`sidePanel`、`activeTab`、`storage`、`scripting`），无泛化 `host_permissions`，配备 16/48/128 PNG 品牌图标与 `system` 主题自适应；支持 **`Alt+Shift+P` 全局快捷打点** 与 `Ctrl/Cmd+Enter` 快捷保存。
- 在任意含 HTML5 `<video>` 或 `<audio>`（支持 `allFrames: true` 穿透嵌套帧、记录 `frameId / mediaKind / courseVersion` 与 Shadow DOM 深度嗅探）的页面只读识别主播放媒体并冻结精准秒数，自动剥离 `utm_*` / `spm_id_from` / `vd_source` 追踪参数规范化 URL 私有持久化笔记；支持显式课程关联、句段包含优先零刷新定位、导出 Markdown、**按 `serverOrigin + userId` 隔离的断网离线学习卡队列（带客户端幂等 ID）**、会话级默认 Token 存储，以及共享 `stream-lifecycle.js` 的 **`visibilitychange`/离线暂停、`Last-Event-ID` 续读与 `BroadcastChannel` 跨标签协调**（**18/18 PASS**）。
