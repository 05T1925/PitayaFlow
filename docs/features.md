# 产品功能说明

> 架构与边界见 [architecture.md](architecture.md)，快速启动与验证见 [runtime-readiness.md](runtime-readiness.md)。

## 1. 双轨面试复盘闭环

- **私有音视频入库与转写**：支持 WAV / MP4 直传及 5 MiB 分片断点续传（`ffprobe` 媒体探测与清单 SHA-256 防错拼），异步转写支持 Bearer SSE 实时句段流与不可变版本修订。
- **自动预标与一键草稿题界**：`GET /api/v1/media/{mediaId}/review/draft-outline` 基于说话人标识与提问规则预览自动预标（显式标注 `AUTO_PRELABEL`），`POST /outline/auto-confirm` 一键保存草稿题界，将逐句手工划题简化为单次确认。
- **双轨复盘报告（`question-review-17`）**：
  - 轨 A 呈现原问题/原回答时间码跳播、服务端确定性五态、锚定 `segment_id` 的结构化 `covered_points`、所选背景材料引用与 7 节纯文本导出；
  - 轨 B 呈现显式标注 `AI_SUGGESTION` 的质量诊断卡（考察意图、答偏提示、技术风险、STAR 缺口与分档，单源协议自动编译提示词）与单题 4 轮模拟追问教练（含历史轮次展示）；
  - 支持单题练习稿持久化编辑、零打分 LCS Diff、V37 单题增量复用预览（只读零锁）与执行。
- **面试缺口 → 公开课学习飞轮**：将复盘缺口匹配至已发布公开课讲解时间段，一键沉淀 `INTERVIEW_GAP` 私有学习卡并支持间隔复习与双向跳转。

## 2. 课程精读、混合检索与双模式课程笔记

- **公开课程发布与讲解转写**：创作者上传草稿、生成版本绑定封面与句级讲解转写，显式发布后进入学习社区；播放令牌经同源 Service Worker 注入，URL 不携带密钥。
- **视频内搜索与引用问答**：词法搜索不调用模型；多轮视频问答支持可选 RRF 混合召回，服务端硬门过滤非法引用，无依据时拒答。
- **分章课程笔记与学习卡**：默认本地确定性抽取（`EXTRACTIVE_LOCAL`），支持按需开启受控模型模式（`MODEL_GENERATED`，经 8 项引文硬门校验且失败无损回退）；支持按单章修订、Markdown 导出与「今日待复习」间隔复习队列。
- **证据核验流水线**：L1 确定性规则快速门（句边界、数字/单位、否定/反义与转折分句拦截）+ 可选 L2 受控语义核验（严格 Rule-First 且失败回退）。

## 3. 学习社区、实时弹幕与创作者评论值守

- **学习社区（`/community`）**：6 频道浏览、网格与沉浸刷课双视图、点赞/收藏/关注/楼中楼评论，以及绑定 `source_version` 的真实观看进度续播。
- **实时弹幕流**：发送弹幕要求 `clientEventId` 幂等键，房间隔离微批 SSE 推送，支持密度调节、仅看提问与减弱动画降级；弹幕归观众观点，不污染权威讲解证据。
- **创作者评论值守（`/creator/watch`）**：安全守卫拦截提示词注入与外链引流，快慢双路径分流，支持透明来源拟稿（`MODEL_GENERATED` / `TEMPLATE_FALLBACK` / `MANUAL_EDITED`）、快捷键审阅与 10 秒可撤销批处理。

## 4. Chrome MV3 全站 `<video>` 伴随侧边栏

- 最小权限声明（`sidePanel`、`activeTab`、`storage`、`scripting`），无泛化 `host_permissions`；配置非 localhost 远程服务端时按需申请单域权限。
- 在任意含 HTML5 `<video>` 的页面只读读取当前播放秒数、标题与 URL，按规范化 URL 私有持久化时间戳笔记；点击笔记优先在当前页零刷新定位 `video.currentTime`，绑定课程后可一键沉淀为 PitayaFlow 私有学习卡。
