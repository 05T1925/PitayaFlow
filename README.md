<div align="center">

# PitayaFlow

面向求学者与求职者的音视频学习、证据问答与面试复盘平台。

以「可回听、有边界、能核验」的逐题面试复盘为核心，在同一多用户权限、证据与异步任务底座上连通**经典影院级课程学习社区、多会话持久化个人助手、交互式 DAG Trace Studio、创作者评论值守与多模态视觉管线**。

[![在线免登录体验](https://img.shields.io/badge/Live_Demo-GitHub_Pages-fb7299?style=flat-square)](https://05t1925.github.io/PitayaFlow/)
[![CI Verify](https://github.com/05T1925/PitayaFlow/actions/workflows/verify.yml/badge.svg)](https://github.com/05T1925/PitayaFlow/actions/workflows/verify.yml)
[![Pages Deploy](https://github.com/05T1925/PitayaFlow/actions/workflows/pages.yml/badge.svg)](https://github.com/05T1925/PitayaFlow/actions/workflows/pages.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-00aeec?style=flat-square)](LICENSE)

[在线体验](https://05t1925.github.io/PitayaFlow/) · [界面与架构预览](#界面与架构预览) · [核心能力](#核心能力) · [个人助手与记忆](#个人助手与宿主守卫记忆) · [Trace Studio](#trace-studio-执行追踪台) · [系统架构](#系统架构) · [压测与实证](#实测与基准证据) · [快速开始](#5-分钟跨平台-docker-一键启动)

</div>

---

## 界面与架构预览

> 无需登录即可在浏览器体验完整演示。当前仓库清单是 **30 部完整原片（13.9 小时，26 组视频雪碧图与 26 张 `960×540` 独立高清海报）+ 8 部特色短片 = 38 件展示作品**，清单与轻量首页摘要由 `node scripts/check_demo_manifest.mjs` 校验，长片资源目录上限为 8 MiB；整站首页仅加载 `67.06 kB`（gzip `19.51 kB`）的轻量清单，首屏 **0 次请求 `1.81 MB` 的 `demoData.js` 重模块**，进入播放或互动时再按需懒加载。另含 73 秒三人角色合成面试音频。GitHub Pages 依赖第三方开放许可媒体源，大原片零入库，流式播放会受外链可用性影响。主要页面、Trace Studio 与双轨面试复盘台均可从演示站进入：[打开 GitHub Pages 零登录墙演示站](https://05t1925.github.io/PitayaFlow/)。

<p align="center">
  <img src="docs/assets/workbench-dual-track.svg" alt="PitayaFlow 双轨面试复盘与课程学习工作台" width="100%" />
</p>

<details>
<summary>展开查看：系统分层架构图与 Trace Studio 可观测视图</summary>

<p align="center">
  <img src="docs/assets/architecture-overview.svg" alt="PitayaFlow 系统分层架构与控制权边界" width="100%" />
</p>

<p align="center">
  <img src="docs/assets/trace-studio-waterfall.svg" alt="PitayaFlow Trace Studio 六阶段瀑布与诚实观测指标" width="100%" />
</p>

</details>

---

## 核心能力

### 1. 经典发现广场、影院播放页与创作者中心

自部署站无需登录即可从发现页或 `/watch/:videoId` 分享链接打开并播放已发布作品。`/api/v1/videos` 与 `/api/v1/public/videos` 的白名单 GET 提供公开详情、默认最高 `1280px` 的清晰封面、显式 UTF-8 `Content-Type` 与 `nosniff` 的字幕流及 Range 播放，其中公开 `play` / `playback` 路径另支持可选身份 `HEAD` 元数据核验。播放写流按响应字节长度分流至独立短/长执行池（默认每实例 8 短流 + 16 长流，耗尽时在打开对象前返回 `503` 与 `Retry-After: 1`），访客首次直达公开单来源视频时精简首屏并延后至首次登录再注册私有媒体 Service Worker；禁用 MQ（`pf.mq.enabled=false`）时跳过空闲 RocketMQ 生产者自动配置，且 Trace 健康摘要精准区分 `LOCAL_POLLING` / `ROCKETMQ_OUTBOX` 及 `RECOVERY_CONSUMED` / `BROKER_PENDING` / `BROKER_ACK`。互动写入需登录；草稿、撤回作品与私人面试资料不进入匿名读路径，对象桶保持私有；公开作品撤回或换源升级后，关联异步任务自动屏蔽旧版回答/引用与线程 ID（`VIDEO_WITHDRAWN` / `VIDEO_VERSION_CHANGED`）、对应死信禁止重放（`409 VIDEO_NOT_PUBLISHED` / `VIDEO_VERSION_CHANGED`）、撤回字幕流同步返回 404，并在撤回提交后按源版本经 Redis Pub/Sub 主动关闭跨实例旧版弹幕 SSE 连接（不误杀新发布版本房间）。全站原生导航与阶段追踪链接统一由 `appHref()` 拼接子路径部署前缀，确保 GitHub Pages 复制链接、新标签页打开与深链首跳均为 `HTTP 200`。

- **公开音视频投稿、完整长片精读与跨语言课程证据问答（Flyway V53–V58）**：支持独立公开草稿分片续传、原生 **MP3 独立音频投稿**（与 MP4 共用公开稿件体系、保留原件及内嵌标签封面、支持时间点分享/弹幕/评论且严格独立于私有面试录音）、无声与零讲解片段发布；作者可在草稿态通过 **`POST /api/v1/videos/{id}/captions/import`** 批量导入同源 WebVTT 字幕（单事务 200 行 `batchUpdate`、不触发外部调用），公开侧提供 **`/captions/page` keyset 游标分页** 与分批短查询的流式 `captions.vtt`/`.srt` 导出（超 20,000 条显式拒绝）；课程多轮证据问答支持全片或最长 5 分钟「指定时段」聚焦（全片可引用片段超 32,768 条或 4 MiB 时提示缩小范围），采用版本与范围绑定的受限证据快照按稀有度与邻近度排序，支持有界中英文技术术语与产品别名双向检索，并在回答写入前逐句回查原始引文分句的主体、动作、对象、极性与数量（分别统计 `uncited_sentence_dropped` 与 `unsupported_sentence_dropped`）；画面抽帧对 10 分钟以上长片按时长分层扩至 **120 帧硬上限**、保留尾部真实锚帧并分账 `real_frames` / `synthetic_fill_frames`（超时降级 `PARTIAL`）；发评论统计同步已移至事务提交后有限重试，消除与弹幕微批的并发 AB-BA 死锁。
- **高密度清透发现页（`/` & `/community`）**：亮暗主题与三区导航（动态/推荐双圆形按钮 + 频道分类 + 快捷直达）、下方全站热搜条（Redis ZSET Top 500 截断 `GET /api/v1/search/trending`）、体验态完整原片与特色短片（带「全部 / 完整原片 / 精选短片」轻巧筛选与悬停雪碧图抽帧预览）、「换一换」真洗牌、**V48 `beforeMetric` 零 `filesort` 复合游标翻页**、URL Query 筛选双向同步与一键重置，以及右侧 Top 10「本周高能学习榜」。
- **顶栏一站式个人闭环**：集成全局实时分组搜索下拉（空聚焦展示本地搜索历史与热搜榜，输入并行调用 `/search/suggest` + `/search` 并支持 `↑/↓/Enter` 键盘高亮导航，MySQL 8.4 `FULLTEXT ngram` 私有面试检索与热搜零隐私泄露隔离）、站内通知铃铛、以及「图标在上 + 文字在下」的 **动态 / 收藏（含 V48 自定义收藏夹）/ 观看历史 / 运行追踪** 入口与独立 **个人助手** 主 CTA。
- **影院播放页解剖结构（`/watch/:videoId`、`/workbench` & `/workbench/:mediaId`）**：支持 `/watch/:videoId?t=` 同视频平滑跳播深链；`minmax(0, 1fr) 380px` 主副双栏；左侧 16:9 播放器支持原生有声 MP4 / MP3 播放（无 URL 或出错时优雅降级至 `6.20 kB` 懒加载 `Canvas+WebAudio` 演示流）、**实时同步 `CC` 字幕轨与一键「复制 / 引用进笔记 / 发送弹幕」闭环**（移动端自适应紧凑布局不遮画面）、单击播放/双击全屏、`buffered` 缓冲轨、**进度条章节刻度点与 hover 预览气泡**、**关灯影院模式**、**多 P 5 秒自动连播取消条**、**高清实拍画面 PNG 截帧记笔记与下载**、倍速持久化、音量滑块、PiP 画中画、完整快捷键（`Space/←→/↑↓/[]/0-9/M/T/F/D/?`）、黑底高能进度条曲线与 64 柱可点击面试音频波形；下方紧贴独立 48px 单行弹幕发射条、**向上悬浮高级弹幕设置弹层**（9 项偏好持久化）、关键帧胶片条、持久化一键三连与**播放页直挂楼中楼可编辑评论区（`PATCH` 编辑 + `edited_at` + 时间码跳播）**；右侧以无膨胀二级分段胶囊无缝融合 **音画融合时序卡（`TemporalVideoContext`，严格区分 `ASR` vs `MANUAL_NARRATION` 来源不失真）**、**自由目标多角色视频 AgentLoop（`POST /api/v1/public/videos/{id}/analysis`，`AUTO` 自动路由 + `Planner → Executor → Critic` 有界 Round 0–2 补检 + 严格请求者隔离，换版自动 `STALE`）**、**超预算代表性观众反馈聚类与安全 CSP HTML 导出（`REPRESENTATIVE_CLUSTERED` 预算门 + `FOR SHARE` 防旧快照 + `pf_feedback_snapshot` 覆盖率真实披露）**、UP 主名片、多 P 合集选集卡、原地可展开助手（`↗` 直达全页 `/assistant`）、带实时搜索框的弹幕列表抽屉与 `/related` 推荐流；写路径采用 **按视频分片微批合写弹幕（`POST /api/v1/videos/{id}/danmu/batch-ingest`，25ms `SKIP LOCKED` 升序批落盘 + 换版 `STALE_DROPPED` 栅栏 + 有界原子估数免逐次 `COUNT(*)`）**，热点读路径接入 **版本化 Redis 7.4 读穿缓存（`danmu_revision` / `comment_revision` 入 Key 零写后脏读 + `pf.cache.read-through-enabled` 运维开关）**，并支持 **Redis Pub/Sub** 跨 API 节点实时弹幕 SSE（单登录用户单房 2 / 全局 8 并发 429 保护）与客户端 `visibilitychange`/离线暂停 + `BroadcastChannel` 跨标签协调。
- **四合一创作者中心（`/creator`）与多栏目 UP 主空间（`/space/:userId`）**：创作者中心新增「数据概览」KPI 看板与 **V48 7 日播放/弹幕/评论可切换柱状趋势图（`daily_trend`）**、多 P 合集新建/删除、评论值守（领域事件解耦）、Trace Studio 2.0 与 RBAC/邀请码/**Outbox 死信一键原子重放运维台**；UP 主空间支持在线编辑个人简介、**自定义收藏夹增删与筛选**，完整呈现 7 大栏目。

### 2. 双轨逐题面试复盘与证据核验流水线（`question-review-18`）

```mermaid
flowchart LR
    Audio["私有音视频 (6格式 / 160 MiB 断点续传)"] --> ASR["异步转写 + 无锁 SSE 句段流"]
    ASR --> Pre["自动 speaker_id 预标 + 草稿题界确认"]
    Pre --> TrackA["轨 A: 确定性事实层 (服务端五态 / segment_id 锚定 / 零 LLM 节奏雷达)"]
    Pre --> TrackB["轨 B: AI 诊断与教练层 (显式 AI_SUGGESTION / 4 轮模拟追问 / 缺口补课飞轮)"]
    TrackA --> Gate["跨语言证据规则门 evidence-rules-3 (92/92 边界 100%, 120 题 98.33%)"]
    TrackB --> Gate
    Gate --> Export["原子发布 + 单题增量复用 (V37) + 7 节同源纯文本导出"]
```

- **轨 A（确定性事实证据层）**：`WAV / MP4 / MP3 / WebM / FLAC / OGG` 上传（流式 SHA-256 与 MinIO 5 MiB 无状态断点续传）、自动 `speaker_id` 预标（`AUTO_PRELABEL`）与一键草稿题界确认、服务端确定性五态派生（`未作答 / 待确认 / 明确表示未接触 / 回答过短 / 有作答`）、结构化 `covered_points` 精确锚定 `segment_id`、零模型消耗的**表达节奏与本人跨场薄弱点雷达**（语速 / 响应延迟 P50 & P95 / `>200ms` 抢话重叠 / 逐轮节奏曲线 / 确定性 STAR 要素线索 / 纵向趋势 `trend_series`）、V37 单题增量复用与 7 节同源纯文本导出。
- **轨 B（显式标注 AI 诊断与教练层）**：单题 `quality_diagnosis` 诊断卡由单源协议编译进含 `## 不可信数据` 注入隔离的提示词并强制打标 `ai_label="AI_SUGGESTION"`；支持接入记忆召回与 KV Prefix 排序的单题 4 轮模拟追问教练、零打分练习稿 LCS Diff 与 V36 面试缺口 → 公开课精准跳播学习飞轮。
- **120 分钟课程管线、30s 静态板书全时间轴采样与 `evidence-rules-3` 证据核验**：公开作品支持最长 **120 分钟**上传与默认分段转写（直传与换源 32 MiB、分片 160 MiB），并支持锁外摘要核验、崩溃后接管合并与 `pf_pipeline_checkpoint` 分段断点续跑；私有录音转写上限为 40 分钟；FFmpeg 9.1 `-fps_mode vfr -skip_frame nokey` + `showinfo` 真实 PTS 抽帧、**全时间轴 30s 静态板书保底采样（`maxStaticGapMs = 30,000 ms` 0 盲区，滑窗 dHash 仅复用视觉/OCR 不删时间锚点）**并持久化缩略图至 MinIO（强 `ETag / 304`），全链路过滤 `KEYFRAME` 占位段杜绝污染；分章课程笔记支持列表与**时间戳思维导图**双视图；跨语言 **`evidence-rules-3`** L1 确定性规则门（边界 **`92/92 = 100%`**、v1 72 题 **`97.22%`**、v2 120 题 **`98.33%`**，Java/Python 100% 同源）+ 默认关闭的可选 L2 语义核验。

---

## 个人助手与宿主守卫记忆

PitayaFlow 在 **Flyway V46–V52** 构建持久化多会话、**10 阶段真上游 SSE 流式个人助手**（`POST /api/v1/companion/chat/stream`，依次推送 `stage / retrieval / delta / done` 实时事件），引入 **Java 21 虚拟线程三路并行前置识别（`PreparationCoordinator`，Mood 分支独立 120ms 超时降级 `UNKNOWN` 不阻塞主链）**、**三档按需历史选择（`NONE / TOPIC / EXACT_TURNS`，`NONE` 同步清空旧滚动摘要与引用，独立技术新主题零污染、相对时间追问精准命中）**、**`next_turn_seq` 锁行成对原子序号与缺号止损滚动摘要**、**`StablePrefix` vs `DynamicTail` 稳定前缀工程（10 轮动态尾部哈希 0 漂移）**、**Cancel-Before-Commit 事务级取消竞争守卫与 SSE `[DONE] + finish_reason` 完整结束校验**、视频换版/撤回 `FOLLOWUP_REUSE` 安全守卫、14 组独立懒加载全场景演示回放、安全 Markdown AST 与 `/` 键盘导航，并配套纳入 CI 硬门禁的 **160 题双语言确定性评测基准（Python 160/160 + 真实 Java 100/100）**：

```mermaid
flowchart LR
    User["用户提问 / 播放页伴随提问"] --> Sec["阶段1: Prompt Injection 安全守卫 (5.89 ms 拦截)"]
    Sec --> Router["阶段2-4: FAQ / 意图路由 / 相对时间窗抽取 / 追问复用判定"]
    Router -->|"弹幕量 / 高能窗 / 昨天"| DanmuSQL["MySQL 真实弹幕时间窗统计 (AUDIENCE_OPINION_NOT_FACT)"]
    Router -->|"同时间窗短追问"| Reuse["FOLLOWUP_REUSE 零重复查库 (P50 11.44 ms, -57.2%)"]
    Router -->|"记忆查询"| Mem["宿主守卫记忆按 owner_id + ACTIVE + version 召回并记 recall_count"]
    Router -->|"课程 / 面试证据问答"| RAG["Okapi BM25 / V47 ngram 检索 + 证据门禁"]
    DanmuSQL --> Suggest["宿主安全记忆建议抽取 (只读气泡, 须用户点击确认)"]
    Reuse --> Suggest
    Mem --> Suggest
    RAG --> Suggest
    Suggest --> SSE["真 SSE 流式 (TTFE 7.01 ms) + 10-Span 热写缓存 & MinIO 异步落盘"]
```

- **真实弹幕时间窗查询、相对时间不误复用与观点隔离**：支持 `ALL / TODAY / YESTERDAY / LAST_7D` 时间窗查询 `pf_video_danmu` 总量、提问占比与 30 秒高能窗口，显式打标 `AUDIENCE_OPINION_NOT_FACT`；同时间窗短追问命中 `FOLLOWUP_REUSE`（实测延迟由 `26.72 ms` 降至 **P50 `11.44 ms`，-57.2%**），切换时间窗追问（如「那昨天呢？」）精准重查而不误复用。
- **宿主守卫个人记忆 2.0（V47–V48）**：模型无写/删记忆工具；每次召回经 `owner_id + ACTIVE + 精确 version` 回表校验并递增 `recall_count` / `last_recalled_at`；支持冲突检测（`POST /api/v1/memory/check-conflicts`）、变更审计（`GET /api/v1/memory/{id}/audit`）、只读 `memory_suggestions`、**全局记忆开关（`PATCH /api/v1/memory/settings`）**、`PINNED` 置顶优先级与「从面试薄弱点一键采纳导入」：

```mermaid
flowchart TB
    Owner["用户经宿主 API 管理个人记忆 (GOAL / PREFERENCE / WEAKNESS / BACKGROUND)"] --> DB[("MySQL pf_user_memory (owner_id + status + version)")]
    Model["受控 Agent / 个人助手 (无写/删记忆工具)"] -->|按需请求召回| Guard["宿主版本守卫: 回表复核 owner_id + ACTIVE + 精确 version"]
    DB --> Guard
    Guard -->|仅放行有效版本| Prompt["隔离注入上下文 (已暂停/撤回版本严禁回流)"]
```

---

## Trace Studio 执行追踪台

Trace Studio（`/traces` 与 `/traces/:attemptId`）按账号隔离运行记录。S26/S34 的 Analytics/Compare/Detail 契约共用零原文结构，标明 `LIVE`（真实）、`DEMO_SYNTHETIC`（合成）或 `STALE`（过时），健康摘要按 `pf.mq.enabled` 区分 `LOCAL_POLLING` 与 `ROCKETMQ_OUTBOX`（含 `local_consumed_count`/`local_queued_count`/`broker_acked_count`），详情返回只读 `delivery_path` 与 `lifecycle_envelope`（`prepared` / `execution` / `evidence_completion` / `usage`）。跨场景或已知模型槽位不同的运行只展示 A/B 描述性差异；正式性能评测还须固定输入、证据版本与预算。离线 JSON/JSONL 导入最多 2 MiB、2,000 个 Span，仅接受白名单字段，不写后端。

```mermaid
flowchart LR
    Exec["受控 Agent / 10 阶段个人助手执行"] --> Hot["AttemptTrace 热写缓存 (0 等待首访 5.13 ms)"]
    Exec --> Meta[("MySQL pf_attempt_trace (V47 覆盖索引) + pf_attempt_metrics (诚实 NULL)")]
    Exec --> Spans[("MinIO 8 字段白名单 10-Span (零原文 / 零密钥)")]
    Hot --> Studio["Trace Studio API (7→2 SQL 合并, P50 4.56 ms)"]
    Meta --> Studio
    Spans --> Studio
    Studio --> DAG["5 态自适应可拖拽/缩放 SVG DAG (ok/error/skipped/blocked/cached) + 甘特双向悬停联动"]
    Studio --> Donuts["同轴 30 天 P50/P95 趋势图 + 6 段上下文甜甜圈 + TTFT/后续生成双色一致性诊断 + 模型配置卡"]
    Studio --> Ledger["场景/异常/安全拦截筛选 + 6 维 A/B 对比 + 实时会话采集 + Call Ledger 与 JSON/JSONL 导入导出"]
```

- **Trace Studio 2.0：5 态交互式 DAG + `NOT_EXECUTED` 机器契约 + A/B 对比**：支持「执行顺序 / 父子关系」切换、鼠标拖拽平移/滚轮缩放、显式区分 `ok / error / skipped / blocked / cached` 与同批次熔断后未启动工具的 **`NOT_EXECUTED`（附 `blocked_by` 因果引用）** 状态并与下方甘特时间轴双向联动高亮；提供 **`/api/v1/traces/compare` A/B 双 Trace 对比（`15.9 ms`）**、**`/api/v1/traces/analytics` 近 30 天 P50/P95 聚合（30 样本 `5ms / 11ms`）**、临界路径瓶颈高亮条、脱敏 JSON 检视与「复制诊断摘要」；右侧配备优先按 `bytes` 绘弧的双甜甜圈图、Token 堆叠条、模型配置卡与 Call Ledger 成本账本。
- **热写缓存秒级可读与离线排障**：结合 `AttemptTraceService` 热写缓存与 `TraceStudioService` 7→2 SQL 合并，12-Span 详情首访即达 **`5.13 ms`**、热读 **P50 `4.56 ms`**；支持按场景/异常/`BLOCKED` 筛选、Trace ID 跳转与离线 JSON/JSONL 导入导出，未上报数值保持真实 SQL `NULL`。

---

## 系统架构

业务后端采用 **Java 21 + Spring Boot 3.5.9 模块化单体（API / Worker 同制品按 `PF_ROLE` 分角色运行）**，持有全部身份、权限、版本、任务与发布资格；Node Agent Runtime 仅承担受控子进程生命周期与结构化观测；前端与 Chrome MV3 扩展均不持有供应商密钥：

```mermaid
flowchart TB
    Web["Vue 3 发现广场 / 影院工作台 / 个人助手 / 创作中心 / Trace Studio"] --> API["Java 业务 API (PF_ROLE=api)"]
    Ext["Chrome MV3 三标签全站视频侧边栏"] --> API
    API --> Cache["Redis 7.4 (单调 Lua 会话撤销 / 版本化读穿缓存 / 单 RTT Lua 热搜 / 分层缓存三防 / 搜索代际失效 / PubSub 弹幕)"]
    API --> DB[("MySQL 8.4.13 (Flyway V1-V58 / 独立 MP3 投稿 / 指定时段问答 / 字幕批导与 V58 覆盖索引 / 流式 VTT / 原子计数与显式对账 / 三入口账本 / 零 filesort 索引)")]
    API --> MinIO[("MinIO (私有媒体 / 256 KiB 流拷贝 / 120 帧分层抽帧与真实尾锚 / 160 MiB 锁外校验分片 / 8 字段 Span)")]
    DB --> Outbox["Outbox 投递 / 管理员死信重放 / 轻量轮询 / 可选 RocketMQ 5.3.4"]
    Outbox --> Worker["Java Worker (PF_ROLE=worker)"]
    Worker --> Media["FFmpeg 9.1 / ffprobe (MediaProcessGuard + 最小环境白名单)"]
    Worker --> Gateway["统一 OutboundHttpGateway (IP 钉扎防 SSRF + 持久账本)"]
    Worker --> Runtime["Node 受控 Agent 运行时 (固定受控基线 + 独占隔离 Home)"]
    Runtime -->|短期 Grant 逐次验权| Bridge["Java 内部桥 (/internal/agent 仅回环)"]
    Bridge --> DB
```

---

## 5 分钟跨平台 Docker 一键启动

支持 **macOS（Apple Silicon / Intel）、Linux 与 Windows（WSL2）**，默认轻量模式无需部署 RocketMQ 即可完整启动 Web + API + Worker + MySQL 8.4.13 + Redis 7.4 + MinIO：

```bash
cp .env.example .env
docker compose up -d --build
```

验证服务健康：

```bash
curl -fsS http://127.0.0.1:18080/actuator/health
curl -fsS http://127.0.0.1:18080/api/v1/auth/config
```

打开浏览器访问 `http://127.0.0.1:18080` 可匿名浏览和播放已发布作品，也可按 `PF_AUTH_REGISTRATION_MODE`（默认 `OPEN`）注册并登录进入工作区（如需启用 RocketMQ 5.3.4 完整异步队列，运行 `PF_MQ_ENABLED=true PF_SPRING_AUTOCONFIGURE_EXCLUDE= docker compose --profile mq up -d --build`）。停止并清理数据卷：

```bash
docker compose down -v
```

## 公开演示与部署口径

- GitHub Pages 在线演示依赖第三方开放许可媒体源。大原片零入库，流式播放受外链可用性影响。
- Docker 是源码本地构建路径，不提供预构建官方镜像。未填外部模型或 ASR Key 时，默认提供完整的确定性学习、互动与复盘底座，外部模型能力需用户自备密钥并按需实测。
- CI 的 PR 与推送运行 `static`：演示清单、`npm run verify:quick` 和 Java 单测。手动或可复用流程选择 Full，或每周定时运行 `integration`：`PF_VERIFY_REQUIRE=integration npm run verify:full` 要求连接 MySQL 8.4.13（Flyway V1–V58）、Redis 7.4、MinIO 并实跑；`SKIP` 不算通过。
- 浏览器扩展无默认泛化 host 权限，只在用户操作时按需申请 optional_host_permissions。Token 默认使用会话级存储，只有用户主动勾选“记住登录”才持久化到本机。
- 仓库代码使用 MIT 许可。演示音视频与字幕遵循各自开放许可，逐文件来源与许可见 `ATTRIBUTION.json`。

### 免登录真实有声交互体验（无需 Docker 或密钥）

- **直接在线体验**：访问 [https://05t1925.github.io/PitayaFlow/](https://05t1925.github.io/PitayaFlow/)。资源清单见 `apps/web/public/demo-media/catalog.json`、`ATTRIBUTION.json`、`apps/web/public/demo-media-long/index.json` 与 `apps/web/src/features/demo/longExtraCatalog.json`。
- **自部署一键灌入真实演示数据**（启动 Docker 栈后手动执行，支持多讨论者账号池 `--comment-accounts` 与重复执行 100% 幂等跳过）：
  ```bash
  python3 scripts/seed_multimodal_demo.py --api-base http://127.0.0.1:18080 --username <your_user> --password <your_pass>
  ```
- **或本地启动前端**：
  ```bash
  npm ci
  npm run web:dev
  # 访问 http://127.0.0.1:5173/?demo=1
  ```

---

## 实测与基准证据

当前已验真栈基线为 **S35（`v0.25.0`）**：MySQL 8.4.13（Flyway V1–V58）+ Redis 7.4 + MinIO + FFmpeg 9.1，**51 类真栈集成 263/263 全通过**（Surefire 193 类 967 项中 948 执行通过、19 条件跳过、0 失败；Web 105 文件 690 项通过、生产首屏 `176.70 kB`；Runtime 136 项中 133 通过 / 3 跳过；Chrome 扩展 18 项通过）。在 S34 撤回内容封闭、非 MQ 投递语义与 Pages 前缀基础上，S35 进一步完成了**公开视频换源正文封闭与旧版死信拒放、RocketMQ 恢复竞态防重投与 `RECOVERY_CONSUMED`/`BROKER_PENDING` 分层、弹幕 SSE 订阅源版本防延迟旧撤回误杀、公开封面 `640→1280px` 清晰度升级、`VideoLearning` 漏网链接与 Trace 嵌套契约加固，以及整站首页 0 加载 `1.81 MB` `demoData.js`（首屏 Demo JS 直降 `-96.3%`）**。以下历史实验保留各自版本与分母；离线测试、浏览器静态演示和单机容器压测均不能代替付费模型实测（`live_paid_llm_asr_called: false`）。

| 验证维度 | 证据层级与环境 | 实测结果 | 可复现入口 / 报告 |
| :--- | :--- | :--- | :--- |
| **S35 换源封闭、恢复竞态分层、SSE 防旧撤回、1280p 封面与首页零加载重包** | 隔离 Docker MySQL 8.4.13（Flyway V1–V58）+ Redis 7.4 + MinIO + 真实 FFmpeg 9.1 + 1:1 Pages 双端真机验收（`live_paid_llm_asr_called: false`） | **51 类真栈集成 `263/263` PASS**（含第 51 类 `S35HardeningAndMediaStorageTest` 4/4；Surefire 193 类 967 项：948 通过 / 19 条件跳过 / 0 失败；Web 105 文件 690 项，首屏 `176.70 kB`；Runtime 133/136 通过；Chrome 扩展 18/18）；**换源封闭**：`v1→v2` 后 `/jobs/{taskId}` 0 旧正文/线程 ID 泄露且旧版死信重放返回 `409 VIDEO_VERSION_CHANGED`；**恢复竞态**：`OutboxPublisher` claim 后二次核验零重投，Trace 精准输出 `RECOVERY_CONSUMED`/`BROKER_PENDING`/`BROKER_ACK` 与 `recovery_consumed_count`；**版本防旧撤回**：真实 Redis 7.4 Pub/Sub 延迟旧撤回 v1 绝不误杀新发布 v2 房间；**1280p 封面**：真实 FFmpeg 抽帧 `1920×1080 → 1280×720`、`480×270 → 480×270`；**首页零加载重包**：桌面真机实测打开 `/PitayaFlow/` 仅下载 3 个 JS（`demoManifest` `67.06 kB` / gzip `19.51 kB`），**`demoData`（`1,809.83 kB`）请求 `0` 次（`-96.3%`）**，33/33 封面 200，点播长片按需懒加载无错 | `PF_VERIFY_REQUIRE=integration npm run verify:full` |
| **S34 撤回内容封闭、非 MQ 投递语义、Pages 前缀与只读生命周期信封** | 隔离 Docker MySQL 8.4.13（Flyway V1–V58）+ Redis 7.4 + MinIO + 真实嵌入式 Tomcat TCP HTTP/1.1 + 1:1 Pages 桌面/移动真机验收（`live_paid_llm_asr_called: false`） | **50 类真栈集成 `259/259` PASS**（含第 50 类 `S34LifecycleAndDeliveryStorageTest` 4/4；Surefire 190 类 942 项：923 通过 / 19 条件跳过 / 0 失败；Web 104 文件 685 项，首屏 `176.65 kB`；Runtime 133/136 通过；Chrome 扩展 18/18）；**撤回封闭**：`/jobs/{taskId}` 0 正文/线程 ID 泄露且死信重放返回 `409 VIDEO_NOT_PUBLISHED`；**投递语义**：关闭 MQ 返回 `LOCAL_POLLING` / `pending_count=0` / `local_consumed_count=1`，切回 MQ `OutboxPublisher` 跳过终态；**真实 HTTP 字幕**：嵌入式 Tomcat 实测 `text/vtt;charset=UTF-8`、`application/x-subrip;charset=UTF-8`、`nosniff` 与撤回即 404；**跨实例 SSE**：真实 Redis 7.4 Pub/Sub 撤回 `afterCommit` 关闭本/远端房间；**Pages 双端真机**：全部 7 处原生 `<a href>` 带 `/PitayaFlow/` 前缀、5 条深链首跳 200、0 错 / 0 本机 404 / `390×844` 0px 横溢 | `PF_VERIFY_REQUIRE=integration npm run verify:full` |
| **S31–S33 课程跨语言证据核验、长课播放分流与语音回包优化** | 隔离 Docker MySQL 8.4.13（Flyway V1–V58）+ Redis 7.4 + MinIO + 20 对独立重建 JVM/Chrome 冷启动与本地双解码干扰实测（`live_paid_llm_asr_called: false`） | **49 类真栈集成 `255/255` PASS**（Surefire 187 类 926 项：908 通过 / 18 条件跳过 / 0 失败；Web 103 文件 681 项，首屏 `175.87 kB`；Runtime 136 项）；**跨语言证据问答**：75 道长课有据题首查空集 `10 → 7`、前五命中 `54 → 58`，同引文分句核验 30 对新题有据保留 `16 → 27`、无据拦截 `20 → 30`（固定内核 30 题 25/25 有据作答、19/25 目标证据命中、5/5 无据拒答；计数量词与部分生活表达仍存在误拒）；**播放长短流与冷启动**：24 长流压测下小段 Range P50 `10.21 ms` / P95 `29.26 ms` 且过载受控 503，20 对新 JVM+Chrome 冷启动导航至目标帧回调中位数 `1,038.0 → 896.9 ms`、P95 `1,626.6 → 1,483.4 ms`（保留 420s 最慢样本 `1,669.4 ms` 及片头点击后/密集字幕未改善事实）；**语音回包**：64 次纯解析 P95 `3.214 → 2.891 ms`，双路解码干扰下回包中位数 `7.233 → 6.737 ms`（无附加干扰 `5.718 → 5.828 ms`） | `PF_VERIFY_REQUIRE=integration npm run verify:full` |
| **S23 全链路完整原片优先体验、全程飞行弹幕与实机闭环** | Vitest 5 + Vite 7 + 真实浏览器两轮桌面（`1440×900`）/ 移动（`390×844`）全链路实机验收（`live_paid_llm_asr_called: false`） | **Web 93 文件 572 项 PASS**（普通构建首屏 JS **`156.82 kB`**）；MP4 优先直放且不静默塌缩回 23s；有状态弹幕引擎按 `--danmu-travel` 全程飞越（实测 `-1193px` 平滑左移未半路卸载）且暂停/播放态自发秒显、评论时间锚点与 `lc-*` 持久化；移动端 `390×844` 播放页遍历 1,526 元素横向溢出 **`0px`** | `npm run web:test && npm run web:build` |
| **S22 真库全栈集成（历史基线）** | 真实 Docker MySQL 8.4.13（Flyway **V1–V58**）+ Redis 7.4 + MinIO + FFmpeg 9.1 | **43/43 集成测试类、213/213 PASS（0 跳过）**（含 `S22RealStackJourneyTest` 双账号弹幕断线补齐/换版/反馈一致/版本化缓存与 V1→V58 跨代迁移）；Java 21 全部 **155 类 747 项（728 项实跑通过，0 失败，ArchUnit 9 条 + Checkstyle 0 违规）**；Web **93 文件 572 项 PASS**；Runtime **132 项 PASS**；`verify:full` **15 passed / 0 failed / 1 skipped (`live`)** | `PF_VERIFY_REQUIRE=integration npm run verify:full` |
| **S22 78 题长片检索 AB 裁决、双账号一致性与实机闭环** | 检索实测使用冻结的 26 部核心长片语料（8,527 条同源字幕、78 题固定分母、10,000 次配对 Bootstrap + 双侧置换检验，`live_paid_llm_asr_called: false`）+ 真实浏览器桌面/窄屏巡检 | **长片检索三臂实证**：5 分钟窗口两阶段方案（A3）虽提升宽区间 `nDCG@10`（单视频 `0.3555→0.4232`, `p=0.0005`），但核心 `MRR@10` 不显著（`p=0.384 / 0.402`）、定位 `H@5` 回落（单视频 `72.0%→70.7%`，全库 `64.0%→54.7%`）、全库跨片概念 MRR 退化且延迟增至 15–89×，据此克制保留现主线不默认加摘要层（`test_long_retrieval.py` **18/18 PASS**）；**实机修复验证**：外链原片去除 `crossorigin` 解除 18 部 FOSDEM 长片 CORS 阻断（21 分钟 `lc-zgc-onramp` 0 报错 HTTP 206 流畅直播），`390×844` 窄屏遍历 1,040 可见元素横向溢出 **`0px`**；创作中心上线草稿 WebVTT 批量导入与统一播放器内核 | [s22-long-retrieval-eval-2026-12-29.json](evals/reports/s22-long-retrieval-eval-2026-12-29.json) |
| **S21 完整长片、字幕批导、抽帧分账与死锁根治** | 真实 Docker MySQL 8.4.13 (V58) + Redis 7.4 + MinIO + FFmpeg 9.1（同机同库基线 vs 候选配对基准，`live_paid_llm_asr_called: false`），冻结检索池为 26 部核心长片 | 字幕批导、游标分页、真实抽帧与 AB-BA 死锁修复：**8,361 条同源字幕（0 越界）**、批导 `123.5 ms`、`/captions/page` 零重零漏、真实帧抽样与候选 **`0` 死锁** | [s21-long-media-benchmark-2026-12-29.json](evals/reports/s21-long-media-benchmark-2026-12-29.json) · [s21-media-corpus-2026-12-29.json](evals/reports/s21-media-corpus-2026-12-29.json) |
| **S20 独立 MP3 音频投稿、长课断点处理与指定时段问答** | 真实 Docker MySQL 8.4.13 (V56–V57) + Redis 7.4 + MinIO + FFmpeg 9.1（`live_paid_llm_asr_called: false`） | 原生 MP3 独立投稿与 MP4 共用公开稿件并隔离私有录音；2 小时低码率合成课 6 窗断点转写与全时间轴抽帧；三页问答读取配对 P50 **`296.881 → 181.002 ms`**；21 分钟技术演讲 27 片上传与尾部跳播验证 | [s20-audio-and-learning-2026-12-29.json](evals/reports/s20-audio-and-learning-2026-12-29.json) |
| **S18 20 部真实原声视频、双 P0 安全、字幕 API 与热点压测** | 真实 Docker MySQL 8.4.13 (V52) + Redis 7.4 + MinIO + FFmpeg 9.1（20 部 FOSDEM 2025/NASA/Blender 原声视频实灌 + 60 并发播放 + 200 弹幕真批 + 并发撤销压测，`live_paid_llm_asr_called: false`） | **20 部音画真同步媒体**：61 文件仅 **`8.06 MiB`**、**复用率 `0.0%`**、20/20 真音轨、音画时长差中位数 `0ms` / 最大 **`42ms`**；V52 流元数据与独立 `ffprobe` **20/20 一致**；`/captions.vtt`（P50 **`3.77ms`**）、`/captions.srt`（P50 **`3.64ms`**）、`/captions?atMs=5000`（P50 **`4.05ms`**）与 `Range 206`（P50 **`12.19ms`**）全部 **20/20 PASS**；多账号种子冷灌 **`13.06s`** / 幂等复灌 **`1.11s`（`11.8×`）**；**热点原子 `recordPlay`**：60 并发首次零丢数（`148.0 QPS`）、10 分钟无锁去重快路径 **`596.5 QPS`（`4.03×`、漂移 `0`）**；**200 条批量弹幕真批**：`100.78ms` 达 **`1,984.6 events/s`（`18.87×` vs 单条串行）** 100% 原序去重；**双 P0 安全**：并发 `logout-all` 后 100/100 旧令牌 **`0` 获准**，记忆开关关闭与过期 0 泄露 | [s18-authentic-media-security-and-perf-benchmark-2026-12-28.json](evals/reports/s18-authentic-media-security-and-perf-benchmark-2026-12-28.json) |
| **S17 多角色 VideoAgentLoop、版本化缓存、30s 板书与聚类** | 真实 Docker MySQL 8.4.13 (V51) + Redis 7.4 + MinIO + FFmpeg 9.1（双实例公平对比压测 + 全网开源有声大片 + 90s 静态白板，`live_paid_llm_asr_called: false`） | **版本化 Redis 7.4 读穿缓存（20c×400，0 错 / 写后 0 脏读）**：`/danmu/window` `653.94 →` **`1,051.82 QPS`（`1.61×` / P95 `-40.42%` / P99 `-54.14%`）**，`/comments?sort=hot` `904.72 →` **`1,186.82 QPS`（`1.31×` / P50 `-27.33%`）**；**30s 静态板书采样**：90s 双切镜静态白板抽帧 `298.86ms`，**`actual_max_static_gap_ms = 30,000 ms`（0 盲区）**；52.2s `w3c-sintel-full-trailer.mp4` `Range 206` `12.18ms`；**VideoAgentLoop**：`AUTO` 路由 **4/4 (100%)**、跨用户泄漏 **`0`**、均值 **`22.45 ms`**（手工讲解不误标 ASR）；**按需历史**：独立问题 `NONE` 跳过 **6/6** 历史，追问「那昨天呢？」精准命中 `EXACT_TURNS`；**代表性反馈聚类**：542 条超预算互动 `44.04 ms` 压至 4 主评 + 6 弹幕（**98.15%** 压缩） | [s17-agent-loop-cache-and-ux-benchmark-2026-12-28.json](evals/reports/s17-agent-loop-cache-and-ux-benchmark-2026-12-28.json) |
| **S16 真实有声一体化、Harness 韧性与热点二次提速** | 真实 Docker MySQL 8.4.13 (V50) + Redis 7.4 + MinIO + FFmpeg 9.1（12 部开源有声 MP4 + 中文面试 MP3 + 双轮幂等灌库 + 1,000 条并发弹幕 + 400 次高并发 Lua 热搜，`live_paid_llm_asr_called: false`） | **弹幕微批二次提速**：有界原子估数消除逐次全量 `COUNT(*)`，8 并发 1,000 条入队 **`766.04 events/s`（`+19.38%` vs S15，累计 `4.44×` vs 同步单写）**、单批 P95 **`331.18 ms`（`-17.65%`）**、端到端 **`701.03 events/s`（`+17.25%`）**、0 错误；**单 RTT Lua 热搜**：20 并发 **`2,100.40 QPS`（P50 `7.64 ms` / P95 `14.11 ms`）**；**一键种子双轮实证**：Run 1 `3.94 s` 全灌 12 部有声 MP4 + 144 UUID5 弹幕 + 24 双人评论 + 中文面试 MP3（`Range 206` 视频 `18.17 ms` / 音频 `8.29 ms`），Run 2 `197.46 ms` 全幂等跳过；V50 工具四分类 CAS、`PROBE`/`AGENT` 满载幂等、Keyset 恢复游标、Cancel-Before-Commit、策略对称与 Node Fail-Closed 全部通过 | [s16-real-media-harness-and-perf-benchmark-2026-12-28.json](evals/reports/s16-real-media-harness-and-perf-benchmark-2026-12-28.json) |
| **S15 全网多格式真视音频、弹幕微批高并发与多模态 AI 压测** | 真实 Docker MySQL 8.4.13 (V49) + Redis 7.4 + MinIO + FFmpeg 9.1（7 份公网 CC0 多格式音视频 + 66 MB 分片 + 1,000 条并发弹幕，`live_paid_llm_asr_called: false`） | **弹幕分片微批合写**：8 并发 1,000 条入队 **`641.66–729.75 events/s`（`3.72×–4.66×` vs 同步单写）**、25ms 调度全量落盘收敛仅 **`114.08 ms`**、端到端 **`3.46×–4.30×`**、**0 死锁 / 0 丢失 / `danmu_count==1000` 精确一致**；**多格式真媒体**：3 部 MP4（960p/720p/10MB）`Range 206` **`11.74–22.94 ms`** & FFmpeg 9.1 关键帧去重 `36.4%`、WebM/MP3/WAV/FLAC 100% 206 且跨用户 `404`、52s 720p 抽 WAV **`89.95 ms`**、**66.32 MB 16 分片上传 `1,176.46 ms`（`53.76 MiB/s`）** & `Range 206` **`6.5 ms`**；音画融合 **`9.20 ms`**、4 模式报告 **`6.34–12.66 ms`**、反馈快照 **`12.93 ms`**（CSP 转义 + 编辑 fail-closed `404`）、撤回视频搜索脏命中 **`1 → 0`**、10 轮稳定前缀 **0 漂移**、Keyset 记忆分页 0 重复 | [s15-multimodal-microbatch-and-ai-benchmark-2026-12-28.json](evals/reports/s15-multimodal-microbatch-and-ai-benchmark-2026-12-28.json) |
| **S14 59 MB 真媒体、V48 零 `filesort` 调优与 4 大故障演练** | 真实 Docker MySQL 8.4.13 (V48) + Redis 7.4 + MinIO + FFmpeg 9.1（`live_paid_llm_asr_called: false`） | **59 MB（15 分片）**大课上传 **`3,356.27ms`（`17.54 MiB/s`）**、`Range 206` **`90.6ms`**；`hot/plays/danmu` 三大排序 `EXPLAIN` **`using_filesort_count = 0`**、`beforeMetric` 3 页 30 条 0 重复、40 次热榜 **P50 `11.5ms`**；45 轮长会话保留最新 80 条与第 45 轮、摘要推进 `turn_seq=82`（**P50 `29.87ms`**）；Trace A/B 对比 **`15.9ms`**；**4 大故障演练全胜**：Outbox 死信管理员重放 **RTO `22.44ms`**（非管理员 `404`）、跨用户 4 端点 **100% 404**、弹幕 SSE 单人第 3 连接 **429** 与 **`158.78ms`** 零泄漏释放、`docker pause redis` 连续读 **0 5xx** 与 **RTO `75.6ms`** 恢复 | [s14-performance-resilience-and-eval-benchmark-2026-12-27.json](evals/reports/s14-performance-resilience-and-eval-benchmark-2026-12-27.json) |
| **160 题个人助手双语言评测基准** | 离线确定性评测（`cases-160.json`，Python CI 硬门禁 `--min-accuracy 0.98` + 真实 Java `S14Assistant100EvalTest` 双重检验） | Python 60/100/120/140/**`160/160 (100.00%)`**、**真实 Java `CompanionAssistantService` 100/100 (100.00%)** | [cases-160.json](evals/assistant/cases-160.json) · [s18-authentic-media-security-and-perf-benchmark-2026-12-28.json](evals/reports/s18-authentic-media-security-and-perf-benchmark-2026-12-28.json) |
| **分层证据规则门（`evidence-rules-3`）** | 离线确定性评测（Java / Python 100% 同源规则，纳入 `verify:quick` 与 `EvidenceBoundarySuiteTest` 回归门） | 边界对抗 **`92/92 (100.00%)`**；72 题 v1 语义集 **`70/72 (97.22%, Macro-F1=0.9722)`**；**120 题多场景 v2 集 `118/120 (98.33%, Macro-F1=0.9833)`** | [s14-performance-resilience-and-eval-benchmark-2026-12-27.json](evals/reports/s14-performance-resilience-and-eval-benchmark-2026-12-27.json) |
| **S18 音画真同步前端、扩展与实机 Chromium 审计** | Vitest 5 + Vite 7 路由懒加载与 `stripDemoMediaForProdPlugin` + 实机 Chromium（Desktop `1440×900` 浅/暗与 Mobile `390×844`） | **85 文件 / 499 用例 PASS**；首屏 `index.js` **`156.29 kB`（`152.63 KiB`，gzip `50.82 kB`）** 0 告警，生产/Docker 构建自动剥离 `demo-media/` 零残留；61 个受控媒体仅 **`8.06 MiB`**（0 复用、最大音画差 `42ms`）；Chrome MV3 扩展 **17/17 PASS**（按源/账号隔离离线队列 + 音频打点）；多端实机复验 20 张独立封面、原生 `<video>` + `<track>` WebVTT 双语字幕同步、3 帧真实关键帧精灵、Sintel 切源、面试 73s `<audio>` 合成标注、14 组助手与 Trace `NOT_EXECUTED`/`blocked_by` **0 控制台错误 / 0 4xx-5xx / 0 横向溢出** | `npm run web:test && npm run web:build` |
| **S13 纵深性能与公网 1080P 真媒体基线** | 真实 Docker MySQL 8.4.13 (V47) + Redis 7.4 + MinIO + FFmpeg 9.1 | `trending?limit=8` 20 线程 **`3,103.6 QPS`** (P50 `4.98ms`)；500 评论登录态分层缓存 **P50 `9.41ms`** (**-72.9%**）；12-Span `Trace Studio` 热写首访 **`5.13ms`** / **P50 `4.56ms`**；SSE **TTFE `7.01ms`** / 追问复用 **P50 `11.44ms`** (**-57.2%**）；1080P 滑窗 dHash 去重 **`50%`** 且 **`keyframe_pollution_detected: false`** | [s13-performance-and-capability-benchmark-2026-12-27.json](evals/reports/s13-performance-and-capability-benchmark-2026-12-27.json) |
| **S11–S12 缓存三防、搜索与 20 并发基线** | 真实 Docker MySQL 8.4.13 + Redis 7.4 + MinIO（50 课程 / 12,000 片段 / 2,500 评论 / 3,000 弹幕，20 并发 × 200 请求，0 失败） | SingleFlight 20 并发冷击穿合并 **`19/20`**；`search_suggest` **`3,804 QPS`**、`watch_history_list` **`3,242 QPS`**、`companion_sessions_list` **`3,071 QPS`**、`global_search` **`2,559 QPS`**、单 RTT Lua 鉴权 **`2,311 QPS`**、404 空值穿透 **`988 QPS`** | [s12-performance-and-capability-benchmark-2026-12-27.json](evals/reports/s12-performance-and-capability-benchmark-2026-12-27.json) · [s11-performance-and-eval-benchmark-2026-12-27.json](evals/reports/s11-performance-and-eval-benchmark-2026-12-27.json) |
| **受控运行时与 50Q 三路检索基准** | Node 24（固定受控基线 + **9 模型槽位** + 主循环接入预算/压缩策略）+ 50 查询双语技术语料 | 运行时与契约 + TypeScript `typecheck` 全绿；50Q 检索 `LIKE2` (`0.9067/0.9276`) → **`BM25` (`MRR@10 0.9367 / nDCG@10 0.9444`)** → **`LocalHybrid RRF` (`0.9367 / 0.9422`)** | [retrieval-three-way-2026-12-27.json](evals/reports/retrieval-three-way-2026-12-27.json) |
| **公平 E2、双轨配对与 k6 压测** | 确定性契约配对（6 用例双轨 + 24 用例 E2 McNemar）+ `grafana/k6:0.55.0` 单机容器压测 | 轨 A 引用 **5/5**、伪造拦截 **6/6**、五态回归 **0%**；k6 单机轻量栈 **8,052 HTTP 请求 / `266.36 req/s` / `0.00%` 错误 / P95 `31.41ms`** | [dual-track-q15-vs-q16-paired-2026-12-27.json](evals/reports/dual-track-q15-vs-q16-paired-2026-12-27.json) · [k6-local-benchmark-2026-12-27.json](evals/reports/k6-local-benchmark-2026-12-27.json) |

---

## 技术栈与架构参考

- **前端与浏览器扩展**：Vue 3.5、Vite 7（路由级懒加载与零循环分包）、Vitest 5、原生 ESM Chrome MV3 扩展
- **业务后端**：Java 21（虚拟线程并行编排）、Spring Boot 3.5.9、Spring JDBC、Flyway（V1–V58）、Micrometer Prometheus（18+ 项业务指标家族）、ArchUnit（9 条边界守门）
- **基础设施**：MySQL 8.4.13（V52–V58 流级媒体探针、独立 MP3 投稿、指定时段问答、WebVTT 字幕批量导入与覆盖索引、流式导出、内容寻址分片唯一绑定、原子计数与显式对账、单事务真批弹幕、三入口统一账本与零 `filesort` 索引）、Redis 7.4（单调 Lua 会话撤销 / 版本化读穿缓存 / 单 RTT Lua 热搜 / 分层缓存三防 / 搜索代际失效 / Pub/Sub 跨节点弹幕 / 断连无感降级）、MinIO（私有对象存储 / 256 KiB 复用流拷贝 / 120 帧分层长片抽帧与真实尾锚 / 160 MiB 分片暂存 / 8 字段零原文 Span）、RocketMQ 5.3.4（可选 profile + Outbox 单事务死信与管理员重放）、FFmpeg 9.1 / ffprobe、Nginx 反代模板
- **Agent 运行时与设计参考**：
  - **受控 Agent Runtime**：以独占子进程、临时隔离 Home 与单场景单只读工具白名单接入。进程内执行网关默认关闭，是否切换由固定分母的真实模型配对评测裁决。
  - **证据与上下文分层**：将原始证据、工作上下文与模型消息分开管理，保留未知状态容错，并以 MySQL 原生事务记录成本与调用账本。
  - **运行时上下文与权限边界**：执行上下文按调用方隔离，压缩后保留提交资格复验与稳健前缀约束，运行时不允许模型自动安装 Skill。

## 架构与文档导航

- 系统分层与控制权边界：[docs/architecture.md](docs/architecture.md)
- 产品功能与使用闭环：[docs/features.md](docs/features.md)
- 运行前置与环境检查：[docs/runtime-readiness.md](docs/runtime-readiness.md)
- 贡献与验证规范：[CONTRIBUTING.md](CONTRIBUTING.md)
- 安全策略与隐私边界：[SECURITY.md](SECURITY.md)

## 安全与诚实边界

- 公开演示不包含真实密钥或私有面试的录音、逐字稿与个人材料；外部出网统一经 `OutboundUrlGuard` + IP 钉扎防 SSRF 与 DNS Rebinding，`pf_user_provider_key` 采用 HKDF-SHA256 + AES-256-GCM 密文托管；Trace Studio 8 字段 Span 严禁落盘原话与提示词。
- 本仓库清晰区分离线确定性验证、真设施集成验证、单机容器压测与**当前基线尚未完成的付费外部模型与多岗位真实录音实测**（`live_paid_llm_asr_called: false`）：默认关闭的 L2 混合语义核验、课程笔记模型模式、直喂执行网关、隔离外链导入器（`pf.import.fetcher-enabled=false`）、远端视觉 OCR 端点与未接入运行时的 BYOK `EMBEDDING` / `ASR` 槽位均需操作者自备密钥与合规语料按需启用并实测验证。

## License

[MIT](LICENSE)
