# 产品功能说明

> 架构与边界见 [architecture.md](architecture.md)，快速启动与验证见 [runtime-readiness.md](runtime-readiness.md)，S11 缓存三防、真实开源媒体与评测报告见 `evals/reports/s11-performance-and-eval-benchmark-2026-12-27.json`。

## 1. 双轨面试复盘闭环

- **6 格式私有音视频入库与 160 MiB 分片续传**：支持 `WAV / MP4 / MP3 / WebM / FLAC / OGG` 直传（≤32 MiB）及 5 MiB 分片断点续传（上限 **160 MiB**，支持本地或 MinIO 无状态暂存、`ffprobe` 媒体探测与清单 SHA-256 防错拼），支持 `206 Partial Content` 精确 MIME 播放、Bearer SSE 实时句段流与不可变版本修订。
- **自动预标与一键草稿题界**：`GET /api/v1/media/{mediaId}/review/draft-outline` 基于说话人标识与提问规则预览自动预标（显式标注 `AUTO_PRELABEL`），`POST /outline/auto-confirm` 一键保存草稿题界，将逐句手工划题简化为单次确认。
- **双轨复盘报告（`question-review-18`）与表达节奏雷达**：
  - 轨 A 呈现原问题/原回答时间码跳播、服务端确定性五态、锚定 `segment_id` 的结构化 `covered_points`、零模型消耗的**表达节奏与本人跨场薄弱点雷达**（`/speech-flow`、`/analytics/weakness-radar`）、所选背景材料引用与 7 节纯文本导出；
  - 轨 B 呈现显式标注 `AI_SUGGESTION` 的质量诊断卡（考察意图、答偏提示、技术风险、STAR 缺口与分档，单源协议含 `## 不可信数据` 注入隔离）与接入精准记忆召回的单题 4 轮模拟追问教练；
  - 支持多轮指代消解真实伴随式助手（`/api/v1/companion/chat`）、单题练习稿持久化编辑、零打分 LCS Diff、V37 单题增量复用预览与执行。
- **面试缺口 → 公开课学习飞轮**：将复盘缺口经 `FULLTEXT ngram` 匹配至已发布公开课讲解时间段，一键沉淀 `INTERVIEW_GAP` 私有学习卡并支持间隔复习与双向跳转。

## 2. 120 分钟课程精读、多模态视觉关键帧与证据问答

- **公开课程发布、120 分钟断点 ASR 与视觉关键帧**：创作者上传最长 **120 分钟**课程，支持基于 `pf_pipeline_checkpoint`（V43）的 20 分钟重叠窗分段转写断点续跑、版本绑定强 `ETag / 304` 封面缓存，以及 `POST /api/v1/videos/{id}/visual-index` 触发的 FFmpeg 场景切分 + 纯 JVM 64 位 dHash 去重与可选 OCR（写入 `VISUAL` 关键帧并通过 `GET /keyframes` 展示）。
- **全站双语检索与引用问答**：MySQL 8.4 原生 `FULLTEXT ngram` 驱动全站分组检索与建议（`GET /api/v1/search`、`/search/suggest`，严禁零命中回退全表 `LIKE` DoS，私有面试严格按 `owner_id` 隔离）；多轮视频问答支持可选 Okapi BM25 + 向量 RRF 混合召回，服务端硬门过滤非法引用，无依据时拒答。
- **分章课程笔记（含思维导图视图）与学习卡**：默认本地确定性抽取（`EXTRACTIVE_LOCAL`），支持按需开启受控模型模式（`MODEL_GENERATED`，经 8 项引文硬门与多单元 L1 矛盾过滤校验且失败无损回退）；支持列表/时间戳思维导图切换、单章修订、Markdown 导出与「今日待复习」间隔复习队列。
- **证据核验流水线**：L1 确定性规则快速门（`evidence-rules-2` Tier A+，边界对抗 **`92/92 = 100%`**，72 题 v1 语义集 **`93.06%`**，120 题多场景 v2 集 **`95.83%`** / `multi_turn_trap` **`100%`** / `ocr_slide` **`100%`**，Java/Python 100% 同源）+ 可选 L2 受控语义核验（严格 Rule-First 且失败回退）。

## 3. 高能学习社区、跨节点弹幕与四合一创作者中心

- **学习社区与通知中心（`/` & `/community`）**：B站式亮暗双主题（WCAG AA ≥4.5:1）、6 频道与排序胶囊（最新/热度/播放/弹幕）、右侧「本周高能学习榜」（`/community/trending`）、全站搜索下拉、顶栏未读红点通知铃铛（`/api/v1/notifications`）、UP 主个人空间（`/space/:userId`）、点赞/收藏/关注/楼中楼评论及绑定 `source_version` 的观看进度续播；热点接口经 Redis 读穿缓存（`CommunityReadCache`）与 Gzip 压缩加速。
- **彩色定位弹幕、高能进度条与跨节点 SSE**：支持 `scroll`/`top`/`bottom` 模式与十六进制颜色的幂等弹幕写入（`clientEventId`），播放器内嵌 40 桶 SVG **高能进度条**（`/danmu/density`）、宽屏模式与一键三连栏；经 `DanmuRoomBroadcaster` + **Redis Pub/Sub** 跨 API 实例推送 SSE，支持半屏防挡字幕、密度调节与减弱动画降级；弹幕归观众观点，不污染权威讲解证据。
- **四合一创作者中心（`/creator`）**：聚合评论值守（安全守卫拦截注入/引流、P1-B 优先分与中文风险标签排序、透明来源拟稿、快捷键审阅与 10 秒可撤销批处理）、我的投稿管理（`/community/my-videos`、频道绑定、一键视觉关键帧索引与观众反馈 HTML 导出）、Trace Studio 六阶段观测与多管理员 RBAC & 邀请码管理。

## 4. Chrome MV3 全站 `<video>` 伴随侧边栏

- 最小权限声明（`sidePanel`、`activeTab`、`storage`、`scripting`），无泛化 `host_permissions`，配备 16/48/128 PNG 品牌图标；配置非 localhost 远程服务端时按需申请单域权限。
- 在任意含 HTML5 `<video>`（含 Shadow DOM / 同源 iframe 深度嗅探）的页面只读识别主播放视频并冻结精准秒数，按规范化 URL 私有持久化时间戳笔记；点击笔记校验当前标签页 URL 匹配后零刷新定位 `video.currentTime`，绑定课程后可一键沉淀为 PitayaFlow 私有学习卡。
