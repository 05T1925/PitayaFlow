# 系统架构与控制权边界

> 本说明介绍 PitayaFlow 的总体分层、核心数据流、安全不变量与架构设计参考。完整功能清单见 [features.md](features.md)，部署与验证指南见 [runtime-readiness.md](runtime-readiness.md)。

## 1. 总体分层架构

PitayaFlow 采用 **模块化单体业务后端（Java 21 + Spring Boot 3.5.9，API / Worker 同制品按 `PF_ROLE` 分角色运行）+ 受控 Agent 子进程运行时（Node.js / DSH）+ Vue 3 前端 + Chrome MV3 扩展** 的清晰分层：

```mermaid
flowchart TB
    Web["Vue 3 发现广场 / 影院工作台 / 个人助手 / 创作中心 / Trace Studio"] --> API["Java 业务 API (PF_ROLE=api)"]
    Ext["Chrome MV3 三标签全站视频侧边栏"] --> API
    API --> DB[("MySQL 8.4.13 (Flyway V1-V47 / heat_score 生成列 / ngram / 三账预算)")]
    API --> Redis[("Redis 7.4 (单 RTT Lua 会话 / 分层缓存三防 / 热搜 ZSET / PubSub 弹幕)")]
    API --> MinIO[("MinIO (私有媒体 / 滑窗 dHash 关键帧 / 分片暂存 / 8 字段 10-Span)")]
    API -->|无锁转写与跨节点实时弹幕 SSE| Web
    DB --> Outbox["Outbox 投递 / 轻量恢复调度 / 可选 RocketMQ 5.3.4"]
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
   - `IdentityService` 支持 `OPEN` / `INVITE` / `ADMIN_ONLY` 三种可配置注册模式、多管理员 RBAC（含最后管理员防降级保护）、`pf_invite_code` 原子邀请码、**单 RTT Redis Lua 会话解析**、登出与全端 `token_epoch` 吊销、真 CIDR 可信代理感知的 IP + 用户名组合限流（PBKDF2 哈希位于行锁事务外），并由 `RequestIdFilter` + `RequestMdcFilter`（>300ms 慢请求追踪）+ `SecurityHeadersFilter` 提供请求可观测与安全响应头。
   - 私有面试录音、转写修订、背景材料、复盘报告与个人助手会话严格按 `owner_id` 隔离（跨用户访问统一返回 `HTTP 404`），与公共视频/学习社区分表分权；`/internal/agent/**` 强制仅限回环访问（非回环返回 403）。
2. **轨 A 事实证据与轨 B AI 诊断显式分离（`question-review-18` & `evidence-rules-2`）**：
   - **轨 A**：录音是实际发言的唯一事实来源；五态（`no_answer` / `uncertain` / `declined` / `too_brief` / `answered`）由 Java 服务端确定性派生；结构化 `covered_points`（`{summary, segment_id, quote}`）必须命中绑定 `answer_refs` 中的精确 `segment_id` 且去标点引文命中原文；跨语言 **`evidence-rules-2`（Tier A+）** L1 规则门确保边界对抗 `92/92 (100%)`、v2 120 题 `95.83%` 且 Java/Python 100% 同源一致。
   - **轨 B**：`quality_diagnosis` 诊断卡完整 5 字段及枚举值与 `## 不可信数据` 防注入段由单源协议 `packages/contracts/s2-review-protocol.json` 自动编译进提示词，服务端强制追加只读 `ai_label="AI_SUGGESTION"` 与免责声明；个人助手的弹幕统计路径强制打标 `AUDIENCE_OPINION_NOT_FACT`，观众弹幕绝不混入权威讲解证据。
3. **分层缓存三防、领域事件解耦、统一 IP 钉扎出网与三账预算**：
   - `CommunityReadCache` 落地 **缓存三防**（JVM `CompletableFuture` SingleFlight 防击穿 + `__PF_404__` 15s 空值哨兵防穿透 + `+20%` 正向 TTL 抖动防雪崩 + 单 RTT 批量失效），并进一步支持 **500 评论登录态分层缓存**（复用匿名 Redis 评论树 + 单条 `IN` 查询补拉本人点赞态）、**`trending` 统一 Top 20 切片缓存**与 **Redis ZSET 热搜榜**（严格仅计入公开视频/片段命中，私有面试独有词严禁泄露进全站热搜）；`CommunityService` 与 `CommentWatchService` 通过 Spring 领域事件 `CommentWatchBatchEvent` 单向解耦。
   - 全部外部调用路径收口于 `OutboundHttpGateway`（`OutboundUrlGuard.validateAndResolve()` 单次解析 + 按需流式请求体 + 泛型 `Flow.Subscription` IP 钉扎消除 DNS Rebinding TOCTOU）+ `DurableCallLedgerService`，并受 `ArchRules`（ArchUnit 9 条规则）静态守护。
   - MySQL 原生预算三账（`pf_budget_ledger`、`pf_agent_call_ledger`、`pf_agent_usage_slot`）配合按 `(owner_id, scope)` 惰性周期重置、`SKIP LOCKED` 对账与滞留 `UNKNOWN` 自动结转，确保并发不超扣且不永久泄漏预留额度。
4. **最小环境白名单子进程与热写零原文 Trace Studio（V41–V47）**：
   - 全部子进程（Node 受控运行时与 FFmpeg 9.1 / FFprobe 媒体工具）均经 `MediaProcessGuard` 并发信号量守卫、清空父进程环境并仅注入最小系统白名单；POSIX 进程组终止后轮询确认。
   - Flyway **V41** 解除未上报指标列伪零（保持真实 SQL `NULL`），**V46** 使 `pf_attempt_trace.job_id` 可空以统一承接个人助手内联执行追踪，**V47** 新增 `(owner_id, created_at DESC, attempt_id DESC)` 覆盖索引；`AttemptTraceService` 异步写前即刻注册热写缓存、`TraceStudioService` 合并为 2 条 SQL（首访 `5.13ms` / P50 `4.56ms`）；MinIO 仅落盘 8 字段脱敏结构化 10-Span，驱动 5 态交互式 SVG DAG + 甘特同屏联动与双甜甜圈，原话、提示词与密钥零落盘。

## 3. 受控运行时与开源工程参考

- **DeepSeek Harness（DSH）**：固定基线 `ce7073d5` 作为当前外部受控 Agent 运行时，以独占子进程、临时隔离 Home 与单场景唯一只读工具接入；默认关闭的 `DirectFeedExecutionGateway` 与 24 用例 `evals/experiments/run_e2_live.py`（含双侧 McNemar 检验）保留了用真模型数据客观裁决是否切回进程内轻量循环的通道。
- **pi**：借鉴其原始证据 / 工作上下文 / 模型消息分层隔离思路，以及持久调用意图与未知状态（`UNKNOWN`）不盲目重放的容错原则，落于 MySQL 持久调用账本与跨边界校验中。
- **Hermes**：借鉴其显式调用方 Scope 隔离、带提交资格校验的上下文压缩思路及稳健前缀原则，指导宿主守卫个人记忆、BYOK 全字段 AAD 绑定与提示词边界设计。

## 4. 代码目录结构

- `apps/web/`：Vue 3.5 + Vite 7 前端（路由级懒加载、零循环分包、79 文件 / 473 用例 PASS，包含 20 课零重复发现广场、`/watch/:videoId` 影院工作台、全页流式个人助手、创作者概览中心、7 栏目 UP 主空间与 5 态 DAG Trace Studio）
- `apps/extension/`：零打包依赖 Chrome MV3 三标签侧边栏扩展（最小权限 `sidePanel / activeTab / storage / scripting`，无泛化 `host_permissions`，支持显式课程绑定与 Markdown 导出）
- `services/backend/`：Java 21 Spring Boot 3.5.9 业务服务、Flyway **V1–V47** 迁移、18 项 Prometheus 指标、MDC 慢请求日志、ArchUnit 规则与 625 项单元/真库集成测试
- `services/agent-runtime/`：Node 受控运行时、隔离桥接、8 模型槽位与真实 `NULL` 语义 Trace 采集
- `packages/contracts/`：Java / JS / Python 跨语言共享 JSON 契约、错误码、协议版本锁（`question-review-18`）与证据规则单一真源（`evidence-rules-2`）
- `evals/`：L1（`95.83%` v2 / `92/92` 边界）/ L2 证据评测、**60 题个人助手确定性评测（`100.00%`）**、50 查询三路检索基准、24 用例 E2 架构对照、双轨复盘配对评测、S10–S13 真实栈压测与 k6 烟雾压测套件
- `deploy/` & 根目录 `Dockerfile` / `docker-compose.yml`：跨平台容器编排、Nginx SSE 反代模板与备份恢复脚本
