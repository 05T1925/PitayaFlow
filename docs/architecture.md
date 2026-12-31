# 系统架构与控制权边界

> 本说明介绍 PitayaFlow 的总体分层、核心数据流、安全不变量与架构设计参考。完整功能清单见 [features.md](features.md)，部署与验证指南见 [runtime-readiness.md](runtime-readiness.md)。

## 1. 总体分层架构

PitayaFlow 采用 **模块化单体业务后端（Java 21 + Spring Boot 3.5.9，API / Worker 同制品按 `PF_ROLE` 分角色运行）+ 受控 Agent 子进程运行时（Node.js / DSH）+ Vue 3 前端 + Chrome MV3 扩展** 的清晰分层：

```mermaid
flowchart TB
    Web["Vue 3 发现广场 / 影院工作台 / 个人助手 / 创作中心 / Trace Studio"] --> API["Java 业务 API (PF_ROLE=api)"]
    Ext["Chrome MV3 三标签全站视频侧边栏"] --> API
    API --> DB[("MySQL 8.4.13 (Flyway V1-V58 / 独立 MP3 投稿 / 指定时段问答 / 字幕批导与 V58 覆盖索引 / 流式 VTT / 原子计数与显式对账 / 三入口账本 / 零 filesort 索引)")]
    API --> Redis[("Redis 7.4 (单调 Lua 会话撤销 / 版本化读穿缓存 / 单 RTT Lua 热搜 / 分层缓存三防 / 搜索代际失效 / PubSub 弹幕)")]
    API --> MinIO[("MinIO (私有媒体 / 256 KiB 流拷贝 / 120 帧分层抽帧与真实尾锚 / 160 MiB 锁外校验分片 / 8 字段 Span)")]
    API -->|无锁转写与跨节点实时弹幕 SSE| Web
    DB --> Outbox["Outbox 投递 / 管理员死信重放 / 轻量轮询 / 可选 RocketMQ 5.3.4"]
    Outbox --> Worker["Java Worker (PF_ROLE=worker)"]
    Worker --> ASR["ASR 适配 / FFmpeg 9.1 (信号量并发守卫 + 最小环境白名单)"]
    Worker --> Gateway["统一 OutboundHttpGateway (IP 钉扎防 SSRF + 持久账本)"]
    Worker --> Runtime["Node 受控 Agent 运行时 (隔离 Home)"]
    Runtime -->|短期 Grant 逐次验权| Bridge["Java 内部桥 (/internal/agent 仅回环)"]
    Bridge --> DB
    Runtime -->|结构化草稿 + 8 字段白名单 Trace| Validate["Java 确定性校验与原子发布"]
    Validate --> DB
```

## 2. 核心控制权不变量

1. **多用户隔离与严格分权**：
   - `IdentityService` 支持 `OPEN` / `INVITE` / `ADMIN_ONLY` 三种可配置注册模式、多管理员 RBAC（含最后管理员防降级保护）、`pf_invite_code` 原子邀请码、**单调递增 Redis Lua 会话撤销（`EPOCH_WRITE_SCRIPT` / `DISABLED:<epoch>`，异常 fail-closed 回查主库，真栈并发压测撤销后 100/100 旧令牌 0 获准）**、登出与全端 `token_epoch` 吊销、真 CIDR 可信代理感知的 IP + 用户名组合限流（PBKDF2 哈希位于行锁事务外），并由 `RequestIdFilter` + `RequestMdcFilter`（>300ms 慢请求追踪）+ `SecurityHeadersFilter` 提供请求可观测与安全响应头。
   - 私有面试录音、转写修订、背景材料、复盘报告与个人助手会话严格按 `owner_id` 隔离（跨用户访问统一返回 `HTTP 404`），与公共视频/学习社区分表分权；`PersonalMemoryService` 在 `recallGuarded` 与普通召回统一强加 `u.memory_enabled=1` 与 `expires_at > CURRENT_TIMESTAMP(3)` 且异常 fail-closed 返回空集；`/internal/agent/**` 强制仅限回环访问（非回环返回 403）。
2. **轨 A 事实证据与轨 B AI 诊断显式分离（`question-review-18` & `evidence-rules-3`）**：
   - **轨 A**：录音是实际发言的唯一事实来源；五态（`no_answer` / `uncertain` / `declined` / `too_brief` / `answered`）由 Java 服务端确定性派生；结构化 `covered_points`（`{summary, segment_id, quote}`）必须命中绑定 `answer_refs` 中的精确 `segment_id` 且去标点引文命中原文；跨语言 **`evidence-rules-3`** L1 规则门确保边界对抗 `92/92 (100%)`、v1 72 题 `97.22%`、v2 120 题 `98.33%` 且 Java/Python 100% 同源一致。
   - **轨 B**：`quality_diagnosis` 诊断卡完整 5 字段及枚举值与 `## 不可信数据` 防注入段由单源协议 `packages/contracts/s2-review-protocol.json` 自动编译进提示词，服务端强制追加只读 `ai_label="AI_SUGGESTION"` 与免责声明；个人助手的弹幕统计路径强制打标 `AUDIENCE_OPINION_NOT_FACT`，观众弹幕绝不混入权威讲解证据。
3. **弹幕分片微批换版栅栏、版本化读穿缓存、30s 静态板书采样、有界 VideoAgentLoop、IP 钉扎出网与精准三账预算**：
   - `DanmuMicroBatchService` 针对热门视频写热点提供 `POST /api/v1/videos/{id}/danmu/batch-ingest` 无锁幂等入队（`pf_danmu_ingest`，冲突 payload 返回 `409`），后台每 25ms `FOR UPDATE SKIP LOCKED` 按 `video_id` 升序批落盘，应用事务内复验视频 `PUBLISHED` 与 `source_version` 将换版/撤回事件标记为 `STALE_DROPPED` 零脏写，仅对 `INSERT IGNORE` 实增行累计计数与推 SSE，并配合有界原子估数免逐次 `COUNT(*)`；`VideoAgentLoopService` 与 `TemporalVideoContextService` 落地有界 `Planner → Executor → Critic`（Round 0–2）自由目标分析与严格 `requester_id` 隐私隔离，真实区分 `ASR` vs `MANUAL_NARRATION` 来源；`VideoFrameExtractor` 与 `VideoVisualPipelineService` 落地全时间轴 30s 静态板书保底采样（`maxStaticGapMs = 30,000 ms` 0 盲区）；`ChunkUploadService` 支持锁外防篡改摘要校验与 `merge_lease_until` + 单调 `fence_token` 崩溃抢占接管；`CommentWatchService` + `FeedbackBudgetSelector` 在超 24,000 字符时自动切入 `REPRESENTATIVE_CLUSTERED` 聚类筛选并保持 `FOR SHARE` 当前读杜绝 RR 旧快照复活撤回评论。
   - `CommunityReadCache` 在 **缓存三防**（SingleFlight 19/20 + `__PF_404__` 空值哨兵 + `+20%` 正向 TTL 抖动 + 单 RTT 批量失效 + Redis `pf:gen:public_search` 代际原子失效 + 断连 0 5xx 降级）基础上，进一步为弹幕回看窗口与热门评论落地 **版本号入 Key 读穿缓存（`danmu_revision` / `comment_revision`，写提交瞬间自动切键空间 0 脏读，配套 `pf.cache.read-through-enabled` 运维开关）**、**单 RTT Lua 热搜（Top 500 截断，私有面试独有词严禁入榜）**与 `trending` Top 20 切片缓存；MySQL 8.4 `pf_video_stats` 采用 `ORDER BY metric DESC, s.video_id ASC` + `beforeMetric` 复合游标消除 `Using filesort`（`using_filesort_count = 0`）；`CommunityService` 与 `CommentWatchService` 通过 Spring 领域事件 `CommentWatchBatchEvent` 单向解耦；`OutboxAdminService` 支持管理员安全原子重放 `DEAD` 死信（非管理员返回 404）。
   - 全部外部调用路径收口于 `OutboundHttpGateway`（单次 DNS 预解析 + 流式 `Flow.Subscription` IP 钉扎消除 DNS Rebinding TOCTOU）+ `DurableCallLedgerService`，并受 `ArchRules`（ArchUnit 9 条规则）静态守护。
   - MySQL 原生预算三账（`pf_budget_ledger`、`pf_agent_call_ledger`、`pf_agent_usage_slot`）在 V52 引入 `budget_unit_kind`（`REQUEST` / `TOKEN`）与 `staged_billable_units`，统一正常提交、重试前恢复与定时孤儿对账三入口账单语义，并对每行对账做异常隔离防止单条脏账阻塞全局恢复；`OutboxPublisher` 死信标记与任务终态在同一事务内原子更新，`WorkerRecoveryScheduler` 具备线程池容量限流保护。
4. **最小环境白名单子进程、四分类熔断 + `NOT_EXECUTED` 批次追踪、三档按需历史与 Trace Studio 2.0（V41–V51）**：
   - 全部子进程（Node 受控运行时与 FFmpeg 9.1 / FFprobe 媒体工具）均经 `MediaProcessGuard` 并发信号量守卫、清空父进程环境并仅注入最小系统白名单；Node 运行时主循环真实接入 `model-budget.mjs` 动态输出裁剪、`context-policy.mjs` 上下文压缩、`createPrefixTracker()` 稳定前缀跟踪、`ToolBatchTracker` 同批次未启动工具 **`NOT_EXECUTED`** 机器契约及 V50 工具故障四分类（`PARAM_CORRECTION` / `EXECUTION_FAILURE` / `POLICY_DENIAL` / `CANCELLED`）单调 CAS 与损坏快照 fail-closed；`bridge.mjs` 在 `allowed=false` 拒付帧中强制置 `draft: null` 杜绝未过审正文越界。
   - Flyway **V41** 解除未上报指标列伪零（保持真实 SQL `NULL`），**V46–V51** 统一承接个人助手内联追踪、覆盖索引、三档按需历史（`NONE/TOPIC/EXACT_TURNS`）、`next_turn_seq` 锁行成对序号与缺号止损滚动摘要、Java 21 虚拟线程三路并行前置识别（Mood 独立超时降级）、Cancel-Before-Commit 取消守卫与 `StablePrefix` / `DynamicTail` 拆分；`AttemptTraceService` 热写缓存配合 7→2 SQL 合并实现首访 `5.13ms` / P50 `4.56ms`，支持 `/api/v1/traces/compare` A/B 对比（`15.9ms`）与 `/api/v1/traces/analytics` 30 天 P50/P95 聚合；MinIO 仅落盘 8 字段脱敏结构化 Span，原话、提示词与密钥零落盘。
5. **长课播放分流、语音流式解析与跨语言分句核验（S31–S33）**：
   - **长课播放与冷启动资源边界**：`PlaybackStreams` 在授权与 Range 校验后按实际响应长度分流（`<= 1 MiB` 走短请求池默认 8 线程，更大区间走长流池默认 16 线程，均可通过 `pf.playback.seek-workers` / `pf.playback.stream-workers` 在 `1..256` 间调整），两池均不排队、耗尽时在打开对象前返回 `503 SERVICE_UNAVAILABLE` + `Retry-After: 1`；公开播放 `play` / `playback` 路径支持可选身份 `HEAD` 且仍核验发布状态与版本；`PlaybackWarmup` 在 `ApplicationReadyEvent` 后仅对本机回环对象存储执行一次可关闭（`PF_MINIO_WARM_PLAYBACK=false`）的异步只读查桶；当 `pf.mq.enabled=false` 时，`MessagingImportFilter`（经 `META-INF/spring.factories` 注册）在 Spring 导入阶段跳过 RocketMQ 生产者自动配置；前端访客直达单来源公开视频时并行预取详情与工作台组件、延后至首次登录再注册私有媒体 Service Worker，并在时长校正时复用同一来源的字幕轨。
   - **语音传输与流式回包边界**：公开视频转写在受限下载时单遍计算摘要并按节流检查租约；固定地址上传经 `ReplayableFileBody` 复用单块缓冲并检查取消与长度，放弃等待时由网关/调用方分别回收未交付或未接管的响应流；`DeepgramAsr` 语音回包由单个虚拟线程任务限量读取（长度头仅作初始容量提示、上限 1 MiB 预分配，按实收字节执行原上限），流式提取话语字段并生成五位 ASCII 段号，保留原始回执、计费与重试语义。
   - **课程问答受限快照与分句级跨语言核验**：`VideoQaService` + `VideoQaRanker` 在单轮执行中使用版本与范围绑定的短期证据快照（全片可引用片段超 32,768 条或 4 MiB 时提示缩小范围），按术语稀有度与邻近字幕排序；`VideoQaVocabulary` 提供有界中英技术术语与产品别名双向扩展且不把扩展词当作原文；写入回答前由 `VideoQaGrounding` 与 `VideoQaRelations` 在原始引文同一分句内核对主体、动作、对象、极性与数量（分别计量 `uncited_sentence_dropped` 与 `unsupported_sentence_dropped`，冲突或超 32 个搭配保守拒绝）。
6. **撤回与换源内容封闭、投递竞态分层、版本感知跨实例 SSE、1280p 封面与首页轻载（S34–S35）**：
   - **撤回/换源封闭与封面/字幕契约**：公开视频进入 `WITHDRAWN` 或换源升级（`media_version < current_source_version`）后，`JobService.view()` 保留审计元数据但屏蔽旧版答案/引用 `result` 与 `thread_id`/`turn_id`（`result_withheld=true` / `VIDEO_WITHDRAWN` 或 `VIDEO_VERSION_CHANGED`），`OutboxAdminService` 拒绝重放已撤回或旧版本死信（`409 VIDEO_NOT_PUBLISHED` / `VIDEO_VERSION_CHANGED`）；`/captions.vtt`（`text/vtt;charset=UTF-8`）与 `/captions.srt`（`application/x-subrip;charset=UTF-8`）显式声明 UTF-8、`private, no-store` 与 `nosniff`，撤回后同步校验返回 `404`；`PublicVideoService.withdraw()` 在事务 `afterCommit` 钩子触发 `DanmuRoomBroadcaster.closeRoomOnWithdraw()` 按订阅 `sourceVersion` 仅关闭 `<= withdrawnVersion` 旧连接并清理对应微批，经 Redis Pub/Sub 跨实例同步关闭且绝不误杀新发布版本房间；`CoverFrames` 公开封面最大宽度上限提升至 `1280px`（`${pf.cover.max-width:1280}`，`-q:v 3`，小片不放大）。
   - **投递竞态闭环、全站前缀与首屏零加载重包**：`OutboxPublisher` 在 CAS claim 后二次确认 `pf_job.status='QUEUED'` 防止恢复调度竞态重投，`TraceStudioService` 精准划分 `BROKER_ACK` / `BROKER_PENDING` / `RECOVERY_CONSUMED` / `LOCAL_CONSUMED` / `LOCAL_QUEUED` / `DEAD_LETTERED` / `DIRECT`，在 `health().outbox` 暴露 `recovery_consumed_count` 并在 `getDetail()` 输出嵌套只读 `lifecycle_envelope`；全站原生导航与 `VideoLearning` 阶段追踪链接统一经 `appHref()` 拼接部署前缀；前端抽离 `demoFeedSummary.json`（`60,349 B`）并将 `DEMO_ACTIVE_TASKS` 迁入 `demoManifest.js`，使整站演示首页首屏仅加载 `67.06 kB` 轻量清单而 0 次请求 `1,809.83 kB` `demoData.js`（`-96.3%`）。

## 3. 受控运行时与开源工程参考

- **DeepSeek Harness（DSH）**：固定基线 `ce7073d5` 作为当前外部受控 Agent 运行时，以独占子进程、临时隔离 Home 与单场景唯一只读工具接入；默认关闭的 `DirectFeedExecutionGateway` 与 24 用例 `evals/experiments/run_e2_live.py`（含双侧 McNemar 检验）保留了用真模型数据客观裁决是否切回进程内轻量循环的通道。
- **pi**：借鉴其原始证据 / 工作上下文 / 模型消息分层隔离思路，以及持久调用意图与未知状态（`UNKNOWN`）不盲目重放的容错原则，落于 MySQL 持久调用账本与跨边界校验中。
- **Hermes**：借鉴其显式调用方 Scope 隔离、带提交资格校验的上下文压缩思路及稳健前缀原则，指导宿主守卫个人记忆、BYOK 全字段 AAD 绑定与提示词边界设计。

## 4. 代码目录结构

- `apps/web/`：Vue 3.5 + Vite 7 前端（30 部 13.9 小时完整长片演示配 26 组雪碧图与 26 张 `960×540` 独立海报 + 8 部特色短片、原生 `<track>` WebVTT 字幕、可搜索逐字稿、Storyboard 预览、整站演示首页 0 加载 `1.81 MB` `demoData.js`、普通生产构建自动剥离 `demo-media/` 与 `demo-media-long/`、生产入口 **`176.70 kB`**、**105 文件 / 690 用例 PASS**）
- `apps/extension/`：零打包依赖 Chrome MV3 三标签侧边栏扩展（最小权限、`Alt+Shift+P` 快捷打点、`allFrames` 穿透、按 `serverOrigin + userId` 隔离离线学习卡与音频打点回跳、会话级默认 Token 存储、流生命周期协调，**18/18 PASS**）
- `services/backend/`：Java 21 Spring Boot 3.5.9 业务服务、Flyway **V1–V58** 迁移、18+ 项 Prometheus 指标、MDC 慢请求日志、ArchUnit 边界规则与 **51 类 263 项真栈集成全通过（Surefire 193 类 967 项：948 执行通过、19 条件跳过、0 失败；Checkstyle 0 违规）**
- `services/agent-runtime/`：Node 受控运行时（**136 项：133 通过 / 3 条件跳过**）、隔离桥接（拒付帧 `draft: null` 零正文泄漏）、**9 模型槽位（含 `companion`）**、主循环预算/压缩/前缀跟踪、四分类跨 Attempt 熔断恢复、`ToolBatchTracker` `NOT_EXECUTED` 终态与真实 `NULL` 语义 Trace 采集
- `packages/contracts/`：Java / JS / Python 跨语言共享 JSON 契约、错误码、协议版本锁（`question-review-18`）与证据规则单一真源（**`evidence-rules-3`**）
- `evals/`：L1（**`98.33%`** v2 / **`97.22%`** v1 / `92/92` 边界）/ L2 证据评测、**160 题个人助手双语言确定性评测（Python 160/160 + Java 100/100）**、78 题长片检索基准、24 用例 E2 架构对照、双轨复盘配对评测、聚焦反馈/补课再练/笔记影响评测与 k6 压测套件
- `deploy/` & 根目录 `Dockerfile` / `docker-compose.yml`：跨平台容器编排、Nginx SSE 反代模板与备份恢复脚本
