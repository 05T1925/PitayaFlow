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

> 无需登录或部署即可直接在浏览器体验重构后的发现广场、影院播放页、独立流式个人助手、5 态交互式 Trace Studio 与双轨面试复盘台：[打开 GitHub Pages 零登录墙演示站](https://05t1925.github.io/PitayaFlow/)（支持亮/暗四层中性灰阶切换、20 门演示课 `4 轮播 + 6 精选 + 10(5×2) 网格` 0 重复、热搜/历史/联想搜索框、`/watch/:videoId` 深链、向上悬浮高级弹幕设置、多 P 合集选集、5 态可拖拽 DAG + 甘特同屏联动与双甜甜圈，严格零写请求）。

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

- **高密度清透发现页（`/` & `/community`）**：全景原创亮/暗顶图横幅、三区导航（动态/推荐双圆形按钮 + 频道分类 + 快捷直达）、下方全站热搜条（Redis ZSET `GET /api/v1/search/trending`）、20 门演示课零重复编排（左 `4` 轮播可点赞/收藏/评论 + 右 `3×2` 精选拼图 + 下方 `5×2` 10 课网格）、封面悬停实时时间预览与稍后再看、卡片骨架屏、「换一换」真洗牌分页去重、排序胶囊（V47 物化 `heat_score` 索引排序）与右侧 Top 10「本周高能学习榜」。
- **顶栏一站式个人闭环**：集成全局实时分组搜索下拉（空聚焦展示本地搜索历史与热搜榜，输入并行调用 `/search/suggest` + `/search` 并支持 `↑/↓/Enter` 键盘高亮导航，MySQL 8.4 `FULLTEXT ngram` 私有面试检索与热搜零隐私泄露隔离）、站内通知铃铛、以及「图标在上 + 文字在下」的 **动态（`/api/v1/community/following-feed`）/ 收藏弹层 / 观看历史弹层（单删与清空）/ 运行追踪** 入口与独立 **个人助手** 主 CTA。
- **影院播放页解剖结构（`/watch/:videoId`、`/workbench` & `/workbench/:mediaId`）**：支持 `/watch/:videoId?t=` 语义化深链直达；`minmax(0, 1fr) 380px` 主副双栏；左侧 16:9 播放器支持单击播放/双击全屏、`buffered` 缓冲轨、音量滑块、PiP 画中画、完整快捷键（`Space/←→/↑↓/[]/0-9/M/T/F/D/?`）、黑底高能进度条曲线与动态可点击面试音频波形；下方紧贴独立 48px 单行弹幕发射条与**向上悬浮高级弹幕设置弹层**（字号/速度/透明度/4 档显示区域/分类型屏蔽/关键词屏蔽/随视频倍速同步，9 项偏好持久化）、真实 FFmpeg 9.1 滑窗 dHash 关键帧缩略图胶片条、持久化一键三连与分层缓存评论区；右侧承接 UP 主名片、**多 P 课程合集选集卡（V47 `pf_course_series`）**、原地可展开内嵌伴随助手、可折叠弹幕列表抽屉与真实 `/related` 推荐流；支持 **Redis Pub/Sub** 跨 API 节点实时弹幕 SSE 与实时在线人数 `event: presence`。
- **四合一创作者中心（`/creator`）与多栏目 UP 主空间（`/space/:userId`）**：创作者中心新增「数据概览」KPI 看板、投稿缩略图管理、评论值守（通过领域事件 `CommentWatchBatchEvent` 与社区模块解耦）、Trace Studio 与带二次确认的 RBAC & 一键复制邀请码管理；UP 主空间支持本人隐藏关注钮与在线编辑个人简介（`PATCH /api/v1/community/me/profile`），上线「投稿 / 热门 / 合集 / 收藏 / 点赞 / 关注 / 简介」7 大栏目。

### 2. 双轨逐题面试复盘与证据核验流水线（`question-review-18`）

```mermaid
flowchart LR
    Audio["私有音视频 (6格式 / 160 MiB 断点续传)"] --> ASR["异步转写 + 无锁 SSE 句段流"]
    ASR --> Pre["自动 speaker_id 预标 + 草稿题界确认"]
    Pre --> TrackA["轨 A: 确定性事实层 (服务端五态 / segment_id 锚定 / 零 LLM 节奏雷达)"]
    Pre --> TrackB["轨 B: AI 诊断与教练层 (显式 AI_SUGGESTION / 4 轮模拟追问 / 缺口补课飞轮)"]
    TrackA --> Gate["跨语言证据规则门 evidence-rules-2 (92/92 边界 100%, 120 题 95.83%)"]
    TrackB --> Gate
    Gate --> Export["原子发布 + 单题增量复用 (V37) + 7 节同源纯文本导出"]
```

- **轨 A（确定性事实证据层）**：`WAV / MP4 / MP3 / WebM / FLAC / OGG` 上传（流式 SHA-256 与 MinIO 5 MiB 无状态断点续传）、自动 `speaker_id` 预标（`AUTO_PRELABEL`）与一键草稿题界确认、服务端确定性五态派生（`未作答 / 待确认 / 明确表示未接触 / 回答过短 / 有作答`）、结构化 `covered_points` 精确锚定 `segment_id`、零模型消耗的**表达节奏与本人跨场薄弱点雷达**（语速 / 响应延迟 P50 & P95 / `>200ms` 抢话重叠 / 逐轮节奏曲线 / 确定性 STAR 要素线索 / 纵向趋势 `trend_series`）、V37 单题增量复用与 7 节同源纯文本导出。
- **轨 B（显式标注 AI 诊断与教练层）**：单题 `quality_diagnosis` 诊断卡由单源协议编译进含 `## 不可信数据` 注入隔离的提示词并强制打标 `ai_label="AI_SUGGESTION"`；支持接入记忆召回与 KV Prefix 排序的单题 4 轮模拟追问教练、零打分练习稿 LCS Diff 与 V36 面试缺口 → 公开课精准跳播学习飞轮。
- **120 分钟课程管线、FFmpeg 9.1 滑窗 dHash 关键帧持久化与分层证据核验**：公开课程支持最长 **120 分钟**探测、160 MiB 断点续传与 `pf_pipeline_checkpoint` 分段重叠转写断点续跑；FFmpeg 9.1 `-fps_mode vfr -skip_frame nokey` + `showinfo` 真实 PTS 抽帧、纯 JVM **最近 5 帧滑动窗口 64 位 dHash** 去重并持久化缩略图至 MinIO（强 `ETag / 304`），全链路过滤 `KEYFRAME` 占位段杜绝污染课程笔记与缺口推荐；分章课程笔记支持列表与**时间戳思维导图**双视图；跨语言 **`evidence-rules-2`（Tier A+）** L1 确定性规则门（边界 **`92/92 = 100%`**、v1 72 题 **`93.06%`**、v2 120 题 **`95.83%`**，Java/Python 100% 同源，CI 地板收紧至 v1 ≥ 0.90 / v2 ≥ 0.92）+ 默认关闭的可选 L2 语义核验。

---

## 个人助手与宿主守卫记忆

PitayaFlow 在 **Flyway V46–V47** 构建持久化多会话、**10 阶段 Schema v2 真 SSE 流式个人助手**（`POST /api/v1/companion/chat/stream`，依次推送 `stage / retrieval / delta / done` 实时事件），提供全页工作台（`/assistant`，支持会话搜索、行内重命名、二次确认删除与底部上下文课程选择器）与播放页原地可展开伴随卡片双入口，并配套纳入 CI 的 **60 题确定性评测基准（60/60 = 100.00%）**：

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
- **宿主守卫个人记忆、冲突检测、审计追踪与安全建议（V47）**：模型无写/删记忆工具；每次召回经 `owner_id + ACTIVE + 精确 version` 回表校验并递增 V47 `recall_count` / `last_recalled_at`；支持冲突检测（`POST /api/v1/memory/check-conflicts`）、变更审计查询（`GET /api/v1/memory/{id}/audit`）与只读 `memory_suggestions`（需用户本人点击「确认存入个人记忆」经宿主 API 落库）：

```mermaid
flowchart TB
    Owner["用户经宿主 API 管理个人记忆 (GOAL / PREFERENCE / WEAKNESS / BACKGROUND)"] --> DB[("MySQL pf_user_memory (owner_id + status + version)")]
    Model["受控 Agent / 个人助手 (无写/删记忆工具)"] -->|按需请求召回| Guard["宿主版本守卫: 回表复核 owner_id + ACTIVE + 精确 version"]
    DB --> Guard
    Guard -->|仅放行有效版本| Prompt["隔离注入上下文 (已暂停/撤回版本严禁回流)"]
```

---

## Trace Studio 执行追踪台

Trace Studio（`/traces` 与 `/traces/:attemptId`）把每次模型运行与个人助手执行透明化为可交互的可视化诊断面板，同时严守**零原话、零提示词、零凭据落盘**红线：

```mermaid
flowchart LR
    Exec["受控 Agent / 10 阶段个人助手执行"] --> Hot["AttemptTrace 热写缓存 (0 等待首访 5.13 ms)"]
    Exec --> Meta[("MySQL pf_attempt_trace (V47 覆盖索引) + pf_attempt_metrics (诚实 NULL)")]
    Exec --> Spans[("MinIO 8 字段白名单 10-Span (零原文 / 零密钥)")]
    Hot --> Studio["Trace Studio API (7→2 SQL 合并, P50 4.56 ms)"]
    Meta --> Studio
    Spans --> Studio
    Studio --> DAG["5 态可拖拽/缩放 SVG DAG (ok/error/skipped/blocked/cached) + 甘特同屏双向联动"]
    Studio --> Donuts["双 SVG 甜甜圈 (bytes 绘弧 hover 联动 + TTFT/Decode) + 模型配置卡"]
    Studio --> Ledger["场景/异常筛选 + Call Ledger 明细 + 离线 JSON/JSONL 导入导出"]
```

- **5 态交互式 DAG + 甘特同屏联动与双环形剖析**：支持「执行顺序 / 父子关系」切换、鼠标拖拽平移、滚轮缩放与一键适配画布，显式区分 `ok / error / skipped / blocked / cached` 五态节点并与下方甘特时间轴双向联动高亮；右侧选中节点详情置顶，配备优先按 `bytes` 绘弧且支持图例双向 hover 联动的「上下文构成」甜甜圈、「响应耗时（TTFT vs Decode）」甜甜圈、Token 堆叠条、模型配置卡与 Call Ledger 成本账本。
- **热写缓存秒级可读与离线排障**：结合 `AttemptTraceService` 热写缓存与 `TraceStudioService` 7→2 SQL 合并，12-Span 详情首访即达 **`5.13 ms`**、热读 **P50 `4.56 ms`**（较 S12 均值 `9.59 ms` 再降 **52.5%**）；支持按场景/异常状态筛选、Trace ID 跳转与无错位 JSON/JSONL 离线导入导出，未上报数值保持真实 SQL `NULL`。

---

## 系统架构

业务后端采用 **Java 21 + Spring Boot 3.5.9 模块化单体（API / Worker 同制品按 `PF_ROLE` 分角色运行）**，持有全部身份、权限、版本、任务与发布资格；Node Agent Runtime 仅承担受控子进程生命周期与结构化观测；前端与 Chrome MV3 扩展均不持有供应商密钥：

```mermaid
flowchart TB
    Web["Vue 3 发现广场 / 影院工作台 / 个人助手 / 创作中心 / Trace Studio"] --> API["Java 业务 API (PF_ROLE=api)"]
    Ext["Chrome MV3 三标签全站视频侧边栏"] --> API
    API --> Cache["Redis 7.4 (单 RTT Lua 会话 / 分层缓存三防 / 热搜 ZSET / PubSub 跨节点弹幕)"]
    API --> DB[("MySQL 8.4.13 (Flyway V1-V47 / heat_score 生成列 / ngram 全文 / 三账预算)")]
    API --> MinIO[("MinIO (私有媒体 / 关键帧缩略图 / 8 字段 Span)")]
    DB --> Outbox["Outbox 投递 / 轻量恢复调度 / 可选 RocketMQ 5.3.4"]
    Outbox --> Worker["Java Worker (PF_ROLE=worker)"]
    Worker --> Media["FFmpeg 9.1 / ffprobe (信号量并发守卫 + 最小环境白名单)"]
    Worker --> Gateway["统一 OutboundHttpGateway (IP 钉扎防 SSRF + 持久账本)"]
    Worker --> Runtime["Node 受控 Agent 运行时 (固定 DSH + 独占隔离 Home)"]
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

打开浏览器访问 `http://127.0.0.1:18080` 即可按 `PF_AUTH_REGISTRATION_MODE`（默认 `OPEN`）注册并登录进入工作区（如需启用 RocketMQ 5.3.4 完整异步队列，运行 `PF_MQ_ENABLED=true PF_SPRING_AUTOCONFIGURE_EXCLUDE= docker compose --profile mq up -d --build`）。停止并清理数据卷：

```bash
docker compose down -v
```

### 免登录合成交互体验（无需 Docker 或密钥）

- **直接在线体验**：访问 [https://05t1925.github.io/PitayaFlow/](https://05t1925.github.io/PitayaFlow/)
- **或本地启动前端**：
  ```bash
  npm ci
  npm run web:dev
  # 访问 http://127.0.0.1:5173/?demo=1
  ```

---

## 实测与基准证据

以下全部为本仓库可复现命令在本地真实基础设施上产出的实测结果（严格区分离线确定性、真设施集成、浏览器实测、单机容器压测与待自备密钥实跑项）：

| 验证维度 | 证据层级与环境 | 实测结果 | 可复现入口 / 报告 |
| :--- | :--- | :--- | :--- |
| **真库全栈集成（V47）** | 真实 Docker MySQL 8.4.13（Flyway **V1–V47**）+ Redis 7.4（分层缓存三防、Lua 鉴权、热搜 ZSET 与真 Pub/Sub）+ MinIO + FFmpeg 9.1 | **33/33 集成测试类、169/169 PASS**；Java 21 全部测试 **625/625 PASS**（含 9 条 ArchUnit 规则 + Checkstyle 0 违规）；`verify:full` **15 passed / 0 failed / 1 skipped (`live`)** | `PF_VERIFY_REQUIRE=integration npm run verify:full` |
| **S13 纵深性能、真 SSE 流式与 MySQL 8.4 EXPLAIN 压测** | 真实 Docker MySQL 8.4.13 (V47) + Redis 7.4 + MinIO + FFmpeg 9.1（0 付费外部 API 调用） | `trending?limit=8` 20 线程并发 **`3,103.6 QPS`** (P50 `4.98ms`)；500 评论登录态分层缓存 **P50 `9.41ms`**（冷查 `34.73ms`，**-72.9%**）；12-Span `Trace Studio` 热写缓存首访 **`5.13ms`** / **P50 `4.56ms`**（**-52.5%** vs S12 `9.59ms`）；10 阶段助手 SSE **TTFE `7.01ms`**（4 类事件）、追问复用 **P50 `11.44ms`** (**-57.2%**)、时间窗「那昨天呢？」**`15.28ms`**、注入拦截 **`5.89ms`**；私有 200 段 `ngram` 搜索 **P50 `6.20ms`**；三大 V47 索引 `EXPLAIN` 100% 命中（0 `filesort`） | [s13-performance-and-capability-benchmark-2026-12-27.json](evals/reports/s13-performance-and-capability-benchmark-2026-12-27.json) |
| **S13 真实公网 1080P 媒体与防污染实测** | 公网开源 1080P 课堂录像 (`13.97 MB`) + 多场景课 (`6.09 MB`) + 私有真语音 WAV (`1.15 MB`) 经真实 API + FFmpeg 9.1 + MinIO | 1080P 上传 **`420.64ms`**、`Range 206` 64KB **`20.82ms`**、FFmpeg 9.1 滑窗 dHash 去重 **`50%`** (`492.2ms`, 4→2 帧)；多场景去重 **`40%`** (`174.5ms`, 5→3 帧)；无音轨视频护栏精准拦截 **`400 AUDIO_TRACK_REQUIRED`**；含 KEYFRAME 视频生成课程笔记 **`21.61ms`** 且 **`keyframe_pollution_detected: false`** | [s13-performance-and-capability-benchmark-2026-12-27.json](evals/reports/s13-performance-and-capability-benchmark-2026-12-27.json) |
| **60 题个人助手确定性评测基准** | 离线确定性评测（`s13-assistant-eval-60-v1`，纳入 `verify:quick` `--min-accuracy 0.95` 硬门禁） | **60/60 (100.00%)**：`intent_faq` 15/15、`reference_time` 12/12、`security_guard` 12/12、`danmu_isolation` 8/8、`followup_reuse` 8/8、`trace_memory_honesty` 5/5 | [s13-assistant-eval-60-2026-12-27.json](evals/reports/s13-assistant-eval-60-2026-12-27.json) |
| **S12 个人助手、Trace DAG 与社区 20 并发基线** | 真实 Docker MySQL 8.4.13 (V46) + Redis 7.4 + MinIO（20 并发 × 200 请求，0 失败） | `watch_history_list` **`3,242.31 QPS`** (P99 `8.58ms`)；`companion_sessions_list` **`3,070.98 QPS`**；`my_favorites` **`2,920.24 QPS`**；`related_videos` **`2,852.72 QPS`**；`following_feed` **`1,755.40 QPS`**；`trace_studio_detail` **`1,004.79 QPS`** | [s12-performance-and-capability-benchmark-2026-12-27.json](evals/reports/s12-performance-and-capability-benchmark-2026-12-27.json) |
| **S11 缓存三防、搜索与高并发基线** | 真实 Docker MySQL 8.4.13 + Redis 7.4 + MinIO（50 课程 / 12,000 片段 / 2,500 评论 / 3,000 弹幕，20 并发 × 200 请求） | SingleFlight 20 并发冷击穿合并 **`19/20`**；404 空值穿透 **`988 QPS`**；`search_suggest` **`3,804 QPS`**；`global_search` **`2,559 QPS` (3.27× vs S10)**；`feed_search` **`2,430 QPS` (2.90×)**；单 RTT Lua 鉴权 **`2,311 QPS`**；热度评论 **`2,189 QPS`**；**18 项** Prometheus 业务指标 | [s11-performance-and-eval-benchmark-2026-12-27.json](evals/reports/s11-performance-and-eval-benchmark-2026-12-27.json) |
| **前端单测、构建与实机 Chromium 审计** | Vitest 5 + Vite 7 路由级懒加载 + 实机 Chromium（Desktop `1440×900` 浅/暗与 Mobile `390×844`） | **79 文件 / 473 用例 PASS**；Vite **`1.14s`** 构建（0 循环块）；S13 实机浏览器 7 项全路由审计（20 课 0 重复发现页、热搜弹窗、`/watch/:videoId`、向上高级弹幕、5 态 DAG+甘特联动、全页流式助手记忆确认、本人 UP 空间 7 栏目与移动端菜单）**0 横向溢出 / 0 控制台错误** | `npm run web:test && npm run web:build` |
| **受控运行时与三标签扩展** | Node 24（固定 DSH 运行时 + 8 模型槽位 + Chrome MV3 三标签侧栏扩展） | 运行时与契约 **118 项（115 pass / 3 DSH-env skip）**；Chrome 扩展 **12/12 PASS**（含 16/48/128 PNG 品牌图标） | `npm run test:runtime && npm run test:extension` |
| **分层证据规则门（`evidence-rules-2`）** | 离线确定性评测（Java / Python 100% 同源规则，纳入 `verify:quick` 与 `EvidenceBoundarySuiteTest` 回归门） | 边界对抗 **`92/92 (100%)`**；72 题 v1 语义集 **`93.06%`**（Macro F1 `0.9302`）；**120 题多场景 v2 集 `95.83%`**（Java/Python **115/120 一致**，`multi_turn_trap` **`100%`**、`ocr_slide` **`100%`**） | [l1-v2-tier-a-plus-2026-12-27.json](evals/reports/l1-v2-tier-a-plus-2026-12-27.json) |
| **50 查询三路双语检索基准** | 离线确定性双语技术语料（40 文档含长转写干扰项 × 50 查询，`LIKE2` vs `BM25` vs `LocalHybrid RRF`） | `LIKE2` (`MRR@10 0.9067 / nDCG@10 0.9276`) → **`BM25` (`0.9367 / 0.9444`)** → **`LocalHybrid RRF` (`0.9367 / 0.9422`)**（Recall@5 均 `1.0000`） | [retrieval-three-way-2026-12-27.json](evals/reports/retrieval-three-way-2026-12-27.json) |
| **公平 E2 & 双轨配对** | 确定性契约配对（6 用例双轨 + 24 用例 E2 对称判分与精确 McNemar 检验） | 轨 A 引用准确率 **5/5**、伪造拦截 **6/6**、五态回归 **0%**；E2 24 用例含分页长转写与双侧 McNemar `HYBRID_ADAPTIVE_ROUTE` 裁决框架 | [dual-track-q15-vs-q16-paired-2026-12-27.json](evals/reports/dual-track-q15-vs-q16-paired-2026-12-27.json) |
| **单机容器烟雾压测** | `grafana/k6:0.55.0` 压测单机 Docker 轻量栈（8 VUs × 30s，认证/健康/社区读路径） | **8,052 HTTP 请求 / 266.36 req/s / 0.00% 错误率 / P50 0.80ms / P95 31.41ms**（非公网多副本写密集压测） | [k6-local-benchmark-2026-12-27.json](evals/reports/k6-local-benchmark-2026-12-27.json) · [压测说明](evals/load/README.md) |

---

## 技术栈与架构参考

- **前端与浏览器扩展**：Vue 3.5、Vite 7（路由级懒加载与零循环分包）、Vitest 5、原生 ESM Chrome MV3 扩展
- **业务后端**：Java 21、Spring Boot 3.5.9、Spring JDBC、Flyway（V1–V47）、Micrometer Prometheus（18 项业务指标家族）、ArchUnit
- **基础设施**：MySQL 8.4.13（`heat_score` 生成列覆盖索引、`FULLTEXT ngram` 含私有面试转写）、Redis 7.4（单 RTT Lua 会话 / 分层缓存三防 / 热搜 ZSET / Pub/Sub 跨节点弹幕）、MinIO（私有对象存储 / 滑窗 dHash 关键帧缩略图 / 无状态分片暂存 / 8 字段零原文 10-Span）、RocketMQ 5.3.4（可选 profile）、FFmpeg 9.1 / ffprobe、Nginx 反代模板
- **Agent 运行时与设计参考**：
  - **DeepSeek Harness（DSH）**：作为当前受控 Agent 外部运行依赖（固定提交 `ce7073d5`），以独占子进程、临时隔离 Home 与单场景单只读工具白名单接入；同时预建了默认关闭的进程内 `DirectFeedExecutionGateway` 与 24 用例对称 McNemar E2 配对评测框架，供操作者凭真实模型数据客观裁决是否切换至进程内网关。
  - **pi**：借鉴其「原始证据 / 工作上下文 / 模型消息」三层分离原则与持久意图 / 未知状态（`UNKNOWN`）容错思想，并结合 MySQL 原生事务落地三账成本与调用账本。
  - **Hermes**：借鉴其显式调用方 Scope 隔离、带提交资格复验的上下文压缩思路及稳健前缀约束（本仓不引入 Python 第二运行时，也不允许模型自动安装运行时 Skill）。

## 架构与文档导航

- 系统分层与控制权边界：[docs/architecture.md](docs/architecture.md)
- 产品功能与使用闭环：[docs/features.md](docs/features.md)
- 运行前置与环境检查：[docs/runtime-readiness.md](docs/runtime-readiness.md)
- 贡献与验证规范：[CONTRIBUTING.md](CONTRIBUTING.md)
- 安全策略与隐私边界：[SECURITY.md](SECURITY.md)

## 安全与诚实边界

- 公开与演示资产不含任何真实密钥、真实录音、逐字稿或个人信息；外部出网统一经 `OutboundUrlGuard` + IP 钉扎防 SSRF 与 DNS Rebinding，`pf_user_provider_key` 采用 HKDF-SHA256 + AES-256-GCM 密文托管；Trace Studio 8 字段 Span 严禁落盘原话与提示词。
- 本仓库清晰区分离线确定性验证、真设施集成验证、单机容器压测与**尚未在公开环境执行的付费外部模型 / 真实多岗位录音实测**（`live_paid_llm_asr_called: false`）：默认关闭的 L2 混合语义核验、课程笔记模型模式、直喂执行网关、隔离外链导入器（`pf.import.fetcher-enabled=false`）、远端视觉 OCR 端点与未接入运行时的 BYOK `EMBEDDING` / `ASR` 槽位均需操作者自备密钥与合规语料按需启用并实测验证。

## License

[MIT](LICENSE)
