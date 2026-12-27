# 产品功能说明

> 架构与边界见 [architecture.md](architecture.md)，快速启动与验证见 [runtime-readiness.md](runtime-readiness.md)，S13 真实全栈压测与 60 题助手基准见 `evals/reports/s13-performance-and-capability-benchmark-2026-12-27.json` 与 `evals/reports/s13-assistant-eval-60-2026-12-27.json`（历史 S11/S12 基准报告同目录留存）。

## 1. 双轨面试复盘闭环

- **6 格式私有音视频入库与 160 MiB 分片续传**：支持 `WAV / MP4 / MP3 / WebM / FLAC / OGG` 直传（≤32 MiB）及 5 MiB 分片断点续传（上限 **160 MiB**，支持本地或 MinIO 无状态暂存、`ffprobe` 媒体探测与清单 SHA-256 防错拼），支持 `206 Partial Content` 精确 MIME 播放、Bearer SSE 实时句段流与不可变版本修订；跨用户访问严格返回 `HTTP 404`。
- **自动预标与一键草稿题界**：`GET /api/v1/media/{mediaId}/review/draft-outline` 基于说话人标识与提问规则预览自动预标（显式标注 `AUTO_PRELABEL`），`POST /outline/auto-confirm` 一键保存草稿题界，将逐句手工划题简化为单次确认。
- **双轨复盘报告（`question-review-18`）与表达节奏雷达**：
  - 轨 A 呈现原问题/原回答时间码跳播、服务端确定性五态、锚定 `segment_id` 的结构化 `covered_points`、零模型消耗的**表达节奏与本人跨场薄弱点雷达**（`/speech-flow`、`/analytics/weakness-radar`：含响应延迟 P50/P95、`>200ms` 抢话重叠、逐轮节奏曲线、确定性 STAR 线索与纵向趋势 `trend_series`）、所选背景材料引用与 7 节纯文本导出；
  - 轨 B 呈现显式标注 `AI_SUGGESTION` 的质量诊断卡（考察意图、答偏提示、技术风险、STAR 缺口与分档，单源协议含 `## 不可信数据` 注入隔离）与接入精准记忆召回的单题 4 轮模拟追问教练；
  - 支持单题练习稿持久化编辑、零打分 LCS Diff、V37 单题增量复用预览与执行。
- **面试缺口 → 公开课学习飞轮**：将复盘缺口经共享 `LexicalTokenizer` + BM25 / `FULLTEXT ngram` 匹配至已发布公开课讲解时间段，一键沉淀 `INTERVIEW_GAP` 私有学习卡并支持间隔复习与双向跳转。

## 2. 10 阶段流式多会话个人助手与宿主守卫记忆

- **全页工作台（`/assistant`）+ 影院原地可展开伴随卡片双入口**：Flyway **V46–V47** 支持多会话持久化 CRUD、会话搜索、行内重命名（`PATCH /api/v1/companion/sessions/{id}`）、二次确认删除与底部上下文课程选择器。
- **10 阶段 Schema v2 编排与真 SSE 流式（`POST /api/v1/companion/chat/stream`）**：依次流式下发 `stage / retrieval / delta / done` 实时事件（首事件 **TTFE `7.01 ms`**）；内置 Prompt Injection 确定性安全护栏（`5.89 ms` 阻断）、相对时间窗识别（`ALL / TODAY / YESTERDAY / LAST_7D`，问「那昨天呢？」精准重查不误复用）、同时间窗追问复用（`FOLLOWUP_REUSE` **P50 `11.44 ms`，-57.2%**）与弹幕观点隔离（`AUDIENCE_OPINION_NOT_FACT`）；60 题确定性评测基准 **60/60 (100.00%)** 纳入 CI 门禁。
- **宿主守卫个人记忆、冲突检测、审计日志与安全建议（`/api/v1/memory`）**：管理 `GOAL / PREFERENCE / WEAKNESS / BACKGROUND` 四类个人记忆，模型无写/删记忆工具；每次召回回表复核 `owner_id + ACTIVE + 精确 version` 并递增 V47 `recall_count / last_recalled_at`；支持冲突检测（`/check-conflicts`）、变更审计（`/{id}/audit`）与只读 `memory_suggestions`（需用户本人点击确认后经宿主接口落库）。

## 3. 5 态交互式 Trace Studio 执行追踪台

- **全链运行追踪（`/traces` 与 `/traces/:attemptId`）**：查看本人有权访问的 Agent 运行与个人助手执行追踪，支持场景/异常状态筛选、**Trace ID 直达定位** 与无错位 **离线 JSON/JSONL 导入导出**。
- **5 态拖拽 DAG + 甘特同屏联动、双甜甜圈与热写零原文 Span**：支持「执行顺序 / 父子关系」切换、鼠标拖拽平移/滚轮缩放/一键适配画布、5 态节点（`ok / error / skipped / blocked / cached`）与甘特时间轴同屏双向联动高亮；右侧选中节点详情置顶，配备优先按 `bytes` 绘弧且支持图例 hover 联动的双甜甜圈图、Token 堆叠条、模型配置卡与 Call Ledger 明细；通过 `AttemptTraceService` 热写缓存与 `TraceStudioService` 7→2 SQL 合并实现 12-Span 详情首访 `5.13ms` / P50 `4.56ms`，原话与密钥零落盘，未上报列保持真实 SQL `NULL`。

## 4. 120 分钟课程精读、多模态视觉关键帧与证据问答

- **公开课程发布、120 分钟断点 ASR 与滑窗 dHash 视觉关键帧**：创作者上传最长 **120 分钟**课程，支持基于 `pf_pipeline_checkpoint`（V43）的 20 分钟重叠窗分段转写断点续跑、无音轨视频护栏（`AUDIO_TRACK_REQUIRED`）、版本绑定强 `ETag / 304` 封面缓存，以及 **FFmpeg 9.1 真实 PTS 抽帧 + 最近 5 帧滑动窗口 64 位 dHash 去重**（实测 1080P 课堂去重率 `50%`、多场景去重率 `40%`），持久化缩略图至 MinIO 且全链路过滤 `KEYFRAME` 占位段杜绝污染课程笔记与缺口推荐。
- **全站双语检索、V47 私有面试 ngram 与隐私安全热搜**：MySQL 8.4 原生 `FULLTEXT ngram` 覆盖公开视频、讲解片段与 **V47 私有面试转写（`ft_pf_transcript_segment_text`，200 段 P50 `6.20ms`）**，支持空聚焦历史+热搜榜（Redis ZSET，仅计公开命中、私有面试独有词严禁入榜）、`/search/suggest` 联想与键盘上下导航；多轮视频问答支持可选 BM25 + 向量 RRF 混合召回。
- **分章课程笔记（含思维导图视图）与学习卡**：默认本地确定性抽取（`EXTRACTIVE_LOCAL`），支持按需开启受控模型模式（`MODEL_GENERATED`，经 8 项引文硬门与多单元 L1 矛盾过滤校验且失败无损回退）；支持列表/时间戳思维导图切换、单章修订、Markdown 导出与「今日待复习」间隔复习队列。
- **证据核验流水线**：L1 确定性规则快速门（`evidence-rules-2` Tier A+，边界对抗 **`92/92 = 100%`**，72 题 v1 语义集 **`93.06%`**，120 题多场景 v2 集 **`95.83%`** / `multi_turn_trap` **`100%`** / `ocr_slide` **`100%`**，Java/Python 100% 同源）+ 默认关闭的可选 L2 受控语义核验。

## 5. 经典影院级学习社区、跨节点弹幕与四合一创作者中心

- **高密度发现广场与顶栏闭环（`/` & `/community`）**：亮/暗四层中性灰阶双主题（WCAG AA ≥4.5:1）、全景顶图、三区导航、下方全站热搜条、20 门演示课零重复（`4 轮播 + 6 精选 + 10(5×2) 网格`）、封面 hover 实时预览与稍后再看、「换一换」真洗牌、卡片骨架屏、V47 `heat_score` 索引排序、Top 10「本周高能学习榜」、热搜联想搜索框、站内通知铃铛与 **动态 / 收藏 / 观看历史** 弹层；热点接口经分层缓存三防（`trending` 20 线程 `3,103.6 QPS`、500 评论登录态 P50 `9.41ms`）与 Gzip 加速。
- **影院播放页、多 P 合集、向上高级弹幕与跨节点 SSE（`/watch/:videoId` & `/workbench`）**：支持 `/watch/:videoId?t=` 深链直达；16:9 播放器支持单击播/双击全屏、`buffered` 轨、音量滑块、PiP、完整快捷键与动态可点击面试波形；独立 48px 弹幕发射条配**向上悬浮高级弹幕设置弹层**（字号/速度/4 档区域/分类型屏蔽/关键词屏蔽/随倍速同步，9 项偏好持久化）；右侧提供 UP 名片、**V47 多 P 课程合集选集卡**、原地可展开内嵌助手、折叠弹幕抽屉与 `/related` 推荐流；支持 Redis Pub/Sub 跨节点弹幕 SSE 与实时在线人数 `event: presence`。
- **四合一创作者中心（`/creator`）与 7 栏目 UP 主空间（`/space/:userId`）**：创作者中心新增「数据概览」KPI 看板、投稿缩略图管理、评论值守（领域事件解耦）、Trace Studio 与带二次确认的 RBAC & 一键复制邀请码管理；UP 主空间支持本人隐藏关注钮与在线编辑个人简介，完整呈现「投稿 / 热门 / 合集 / 收藏 / 点赞 / 关注 / 简介」7 栏目。

## 6. Chrome MV3 全站 `<video>` 三标签伴随侧边栏

- 最小权限声明（`sidePanel`、`activeTab`、`storage`、`scripting`），无泛化 `host_permissions`，配备 16/48/128 PNG 品牌图标；配置非 localhost 远程服务端时按需申请单域权限。
- 在任意含 HTML5 `<video>`（含 Shadow DOM / 同源 iframe 深度嗅探）的页面只读识别主播放视频并冻结精准秒数，按规范化 URL 私有持久化时间戳笔记；支持显式课程关联下拉、空态引导、零刷新定位 `video.currentTime`、一键导出 Markdown 以及一键沉淀为 PitayaFlow 私有学习卡。
