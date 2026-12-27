# 系统架构与控制权边界

> 本说明介绍 PitayaFlow 的总体分层、核心数据流、安全不变量与架构设计参考。完整功能清单见 [features.md](features.md)，部署与验证指南见 [runtime-readiness.md](runtime-readiness.md)。

## 1. 总体分层架构

PitayaFlow 采用 **模块化单体业务后端（Java 21 + Spring Boot 3.5.9，API / Worker 同制品按 `PF_ROLE` 分角色运行）+ 受控 Agent 子进程运行时（Node.js / DSH）+ Vue 3 前端 + Chrome MV3 扩展** 的清晰分层：

```mermaid
flowchart TB
    Web["Vue 3 工作台 / 社区 / 值守 / Trace Studio"] --> API["Java 业务 API (PF_ROLE=api)"]
    Ext["Chrome MV3 全站视频侧边栏"] --> API
    API --> DB[("MySQL 8.4.13 (Flyway V1-V40)")]
    API --> Redis[("Redis 7.4 (会话 / 限流 / 额度 Lua)")]
    API --> MinIO[("MinIO (私有媒体与不可变对象)")]
    API -->|无锁转写与实时弹幕 SSE| Web
    DB --> Outbox["Outbox 投递 / 轻量恢复调度"]
    Outbox --> Worker["Java Worker (PF_ROLE=worker)"]
    Worker --> ASR["ASR 适配 / ffprobe (最小环境白名单)"]
    Worker --> Gateway["统一 OutboundHttpGateway + 持久账本"]
    Worker --> Runtime["Node 受控 Agent 运行时 (隔离 Home)"]
    Runtime -->|短期 Grant 逐次验权| Bridge["Java 内部桥 (/internal/agent)"]
    Bridge --> DB
    Runtime -->|结构化草稿 + 8 字段白名单 Trace| Validate["Java 确定性校验与原子发布"]
    Validate --> DB
```

## 2. 核心控制权不变量

1. **多用户隔离与严格分权**：
   - `IdentityService` 支持 `OPEN` / `INVITE` / `ADMIN_ONLY` 三种可配置注册模式、`pf_invite_code` 原子邀请码、登出与全端 `token_epoch` 吊销、IP + 用户名组合限流（PBKDF2 哈希位于行锁事务外）。
   - 私有面试录音、转写修订、背景材料与复盘报告严格按 `owner_id` 隔离，与公共视频/学习社区分表分权，绝不跨账号泄露。
2. **轨 A 事实证据与轨 B AI 诊断显式分离（`question-review-17`）**：
   - **轨 A**：录音是实际发言的唯一事实来源；五态（`no_answer` / `uncertain` / `declined` / `too_brief` / `answered`）由 Java 服务端确定性派生；结构化 `covered_points`（`{summary, segment_id, quote}`）必须命中绑定 `answer_refs` 中的精确 `segment_id` 且去标点引文命中原文。
   - **轨 B**：`quality_diagnosis` 诊断卡完整 5 字段及枚举值由单源协议 `packages/contracts/s2-review-protocol.json` 自动编译进提示词，服务端强制追加只读 `ai_label="AI_SUGGESTION"` 与免责声明；配合自动预标（`AUTO_PRELABEL`）与 4 轮模拟追问教练。
3. **统一出网、防 SSRF 与三账预算**：
   - 全部 8 条外部调用路径（模型、ASR、向量、评论值守、课程笔记、L2 核验、追问教练、直喂网关）均收口于 `OutboundHttpGateway` + `OutboundUrlGuard` + `DurableCallLedgerService`，并受 `ArchRules`（ArchUnit）静态守护。
   - MySQL 原生预算三账（`pf_budget_ledger`、`pf_agent_call_ledger`、`pf_agent_usage_slot`）配合按 `(owner_id, scope)` 惰性周期重置、`SKIP LOCKED` 对账与非任务域滞留 `UNKNOWN` 自动结转，确保并发不超扣且不永久泄漏预留额度。
4. **最小环境白名单子进程与零原文观测**：
   - 全部子进程（Node 受控运行时与 FFmpeg/FFprobe 媒体工具）均清空父进程环境并仅注入最小系统白名单，阻断数据库、Redis、MinIO、BYOK 主密钥与供应商密钥透传；POSIX 进程组终止后轮询确认。
   - Trace Studio 仅落盘 8 字段脱敏结构化 Span 与耗时/Token 计数，桥接失败日志自动脱敏 URL 与凭据，绝不落盘原始逐字稿、提示词或密钥。

## 3. 受控运行时与开源工程参考

- **DeepSeek Harness（DSH）**：固定基线 `ce7073d5` 作为当前外部受控 Agent 运行时，以独占子进程、临时隔离 Home 与单场景唯一只读工具接入；默认关闭的 `DirectFeedExecutionGateway` 与 `evals/experiments/run_e2_live.py` 保留了用真模型数据客观裁决是否切回进程内轻量循环的通道。
- **pi**：借鉴其原始证据 / 工作上下文 / 模型消息分层隔离思路，以及持久调用意图与未知状态（`UNKNOWN`）不盲目重放的容错原则，落于 MySQL 持久调用账本与跨边界校验中。
- **Hermes**：借鉴其显式调用方 Scope 隔离、带提交资格校验的上下文压缩思路及稳健前缀原则，指导宿主守卫个人记忆、BYOK 全字段 AAD 绑定与提示词边界设计。

## 4. 代码目录结构

- `apps/web/`：Vue 3.5 + Vite 7 前端（路由按需懒加载，首屏 JS 主包 `<220 kB`）
- `apps/extension/`：零打包依赖 Chrome MV3 扩展（最小权限 `sidePanel / activeTab / storage / scripting`，无泛化 `host_permissions`）
- `services/backend/`：Java 21 Spring Boot 业务服务、Flyway V1–V40 迁移与单元/集成测试
- `services/agent-runtime/`：Node 受控运行时、隔离桥接与结构化 Trace 采集
- `packages/contracts/`：Java / JS / Python 跨语言共享 JSON 契约、错误码与协议版本锁
- `evals/`：L1/L2 证据评测、E2 架构对照、双轨复盘配对评测与 k6 压测套件
- `deploy/` & 根目录 `Dockerfile` / `docker-compose.yml`：跨平台容器编排与隔离环境模板
