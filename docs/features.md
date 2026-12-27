# 产品功能说明

> 架构与边界见 [architecture.md](architecture.md)，快速启动与验证见 [runtime-readiness.md](runtime-readiness.md)，S12 真实全栈与真媒体压测报告见 `evals/reports/s12-performance-and-capability-benchmark-2026-12-27.json`（S11 缓存三防与评测报告见 `evals/reports/s11-performance-and-eval-benchmark-2026-12-27.json`）。

## 1. 双轨面试复盘闭环

- **6 格式私有音视频入库与 160 MiB 分片续传**：支持 `WAV / MP4 / MP3 / WebM / FLAC / OGG` 直传（≤32 MiB）及 5 MiB 分片断点续传（上限 **160 MiB**，支持本地或 MinIO 无状态暂存、`ffprobe` 媒体探测与清单 SHA-256 防错拼），支持 `206 Partial Content` 精确 MIME 播放、Bearer SSE 实时句段流与不可变版本修订；跨用户访问严格返回 `HTTP 404`。
- **自动预标与一键草稿题界**：`GET /api/v1/media/{mediaId}/review/draft-outline` 基于说话人标识与提问规则预览自动预标（显式标注 `AUTO_PRELABEL`），`POST /outline/auto-confirm` 一键保存草稿题界，将逐句手工划题简化为单次确认。
- **双轨复盘报告（`question-review-18`）与表达节奏雷达**：
  - 轨 A 呈现原问题/原回答时间码跳播、服务端确定性五态、锚定 `segment_id` 的结构化 `covered_points`、零模型消耗的**表达节奏与本人跨场薄弱点雷达**（`/speech-flow`、`/analytics/weakness-radar`：含响应延迟 P50/P95、`>200ms` 抢话重叠、逐轮节奏曲线、确定性 STAR 线索与纵向趋势 `trend_series`）、所选背景材料引用与 7 节纯文本导出；
  - 轨 B 呈现显式标注 `AI_SUGGESTION` 的质量诊断卡（考察意图、答偏提示、技术风险、STAR 缺口与分档，单源协议含 `## 不可信数据` 注入隔离）与接入精准记忆召回的单题 4 轮模拟追问教练；
  - 支持单题练习稿持久化编辑、零打分 LCS Diff、V37 单题增量复用预览与执行。
- **面试缺口 → 公开课学习飞轮**：将复盘缺口经共享 `LexicalTokenizer` + BM25 / `FULLTEXT ngram` 匹配至已发布公开课讲解时间段，一键沉淀 `INTERVIEW_GAP` 私有学习卡并支持间隔复习与双向跳转。

## 2. 持久化多会话个人助手与宿主守卫记忆

- **全页工作台（`/assistant`）+ 影院伴随卡片双入口**：Flyway **V46** 新增 `pf_companion_session` 与 `pf_companion_message` 实现多会话持久化 CRUD（列表、新建、查看历史、删除），支持跨页同步上下文。
- **6 意图确定性前置路由与追问复用**：支持 `DANMU_METRICS`（真实 MySQL 弹幕总量、提问型占比与 30 秒高能窗口聚合，显式标注 `evidence_tier: AUDIENCE_OPINION_NOT_FACT`）、`FOLLOWUP_REUSE`（同会话追问直接复用首轮结构化结果，实测延迟降低 **46.4%**、10 并发吞吐提升 **1.52×**）、`MEMORY_RECALL`、`COURSE_QA`、`INTERVIEW_COACH` 与 `GENERAL`。
- **宿主守卫个人记忆（`/api/v1/memory`）**：管理 `GOAL / PREFERENCE / WEAKNESS / BACKGROUND` 四类个人记忆，模型无写/删记忆工具，召回前严格按 `owner_id + ACTIVE + 精确 version` 回表校验。

## 3. 交互式 Trace Studio 执行追踪台

- **全链运行追踪（`/traces` 与 `/traces/:attemptId`）**：查看本人有权访问的 Agent 运行与个人助手执行追踪，支持 **Trace ID 直达定位** 与 **离线 JSON/JSONL 导入导出**。
- **SVG DAG、双甜甜圈与零原文 8 字段 Span**：支持「执行顺序 / 父子关系」交互式拖拽缩放 DAG；独立双甜甜圈图展示「上下文构成（`estimated_bytes` KiB + Token 双标）」与「响应耗时（TTFT vs 后续响应 + `decode_tokens_per_sec`）」，配套 Token 堆叠条、甘特时间标尺、Call Ledger 账本明细与预算健康摘要；MinIO 仅落盘 8 字段脱敏结构化 Span，原话、提示词与密钥零泄露，未上报数值保持真实 SQL `NULL`。

## 4. 120 分钟课程精读、多模态视觉关键帧与证据问答

- **公开课程发布、120 分钟断点 ASR 与视觉关键帧持久化**：创作者上传最长 **120 分钟**课程，支持基于 `pf_pipeline_checkpoint`（V43）的 20 分钟重叠窗分段转写断点续跑、版本绑定强 `ETag / 304` 封面缓存，以及 `POST /api/v1/videos/{id}/visual-index` 触发的 **FFmpeg 9.1 `-fps_mode vfr -skip_frame nokey` + `showinfo` 真实 PTS** 抽帧 + 纯 JVM 64 位 dHash 去重，将关键帧 JPEG 缩略图持久化至 MinIO 并支持 `GET /keyframes/{unitId}/image` 强 `ETag / 304 Not Modified`。
- **全站双语检索与引用问答**：MySQL 8.4 原生 `FULLTEXT ngram` + 15s 公开搜索 SingleFlight 缓存驱动全站分组检索与建议（`GET /api/v1/search`、`/search/suggest`，私有面试严格绕过缓存按 `owner_id` 直查）；多轮视频问答支持可选 Okapi BM25 + 向量 RRF 混合召回，服务端硬门过滤非法引用，无依据时拒答。
- **分章课程笔记（含思维导图视图）与学习卡**：默认本地确定性抽取（`EXTRACTIVE_LOCAL`），支持按需开启受控模型模式（`MODEL_GENERATED`，经 8 项引文硬门与多单元 L1 矛盾过滤校验且失败无损回退）；支持列表/时间戳思维导图切换、单章修订、Markdown 导出与「今日待复习」间隔复习队列。
- **证据核验流水线**：L1 确定性规则快速门（`evidence-rules-2` Tier A+，边界对抗 **`92/92 = 100%`**，72 题 v1 语义集 **`93.06%`**，120 题多场景 v2 集 **`95.83%`** / `multi_turn_trap` **`100%`** / `ocr_slide` **`100%`**，Java/Python 100% 同源）+ 默认关闭的可选 L2 受控语义核验。

## 5. 经典影院级学习社区、跨节点弹幕与四合一创作者中心

- **高密度发现广场与顶栏闭环（`/` & `/community`）**：亮/暗四层中性灰阶双主题（WCAG AA ≥4.5:1）、全景顶图、三区导航、左 `2×2` 无裁切轮播 + 右 `3×2` 精选拼图 + 下方 5 列课程网格、「换一换」洗牌、卡片骨架屏、右侧 Top 10「本周高能学习榜」、全站搜索下拉、顶栏通知铃铛与 **动态（`/community/following-feed`）/ 收藏 / 观看历史（支持单删与清空）** 快捷弹层；热点接口经 Redis 缓存三防（SingleFlight + 404 空值哨兵 + TTL 抖动）与 Gzip 加速。
- **影院播放页、彩色定位弹幕与跨节点 SSE**：16:9 播放器黑底内嵌 40 桶 SVG 高能进度条与控制栏、独立紧贴下方的 48px 白色弹幕发射条（`scroll`/`top`/`bottom` + 十六进制色值 + UUID 幂等防重）、真实关键帧缩略图胶片条、可折叠弹幕抽屉、`Space/F/D/?` 快捷键弹框、持久化一键三连、热度/点赞/UP 置顶评论区与接入 `/related` 的竖排推荐流；经 `DanmuRoomBroadcaster` + **Redis Pub/Sub** 跨 API 实例推送 SSE。
- **四合一创作者中心（`/creator`）与 UP 主空间（`/space/:userId`）**：聚合评论值守、投稿管理、Trace Studio 与多管理员 RBAC & 邀请码管理。

## 6. Chrome MV3 全站 `<video>` 三标签伴随侧边栏

- 最小权限声明（`sidePanel`、`activeTab`、`storage`、`scripting`），无泛化 `host_permissions`，配备 16/48/128 PNG 品牌图标；配置非 localhost 远程服务端时按需申请单域权限。
- 在任意含 HTML5 `<video>`（含 Shadow DOM / 同源 iframe 深度嗅探）的页面只读识别主播放视频并冻结精准秒数，按规范化 URL 私有持久化时间戳笔记；点击笔记校验当前标签页 URL 匹配后零刷新定位 `video.currentTime`，绑定课程后可一键沉淀为 PitayaFlow 私有学习卡。
