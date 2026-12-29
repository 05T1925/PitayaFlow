# apps/web 前端（Vue 3 + Vite）

PitayaFlow Web 前端：融合单场面试复盘三栏工作台、左右双栏联动工作台、学习社区（精选焦点 + 沉浸播放）、实时弹幕舞台、创作者评论值守收件箱与 Trace Studio。采用**自研轻量 history 路由**（不依赖 `vue-router`），构建产物为纯静态 SPA。

公开播放复用作品 ID。播放器按 `media_kind` 创建音频或视频元素。MP3 不启动悬浮视频，也不展示画面工具。静态构建按作品生成带路径前缀的播放页，预加载播放器与目录模块。面试专属面板和非默认标签按需加载，普通部署不生成样例媒体目录。

## 路由（9 条，[`src/router.js`](src/router.js) 为唯一事实来源）

支持深链刷新恢复、浏览器前进/后退，以及 `?demo=1`（或 `?demo` / `?demo=true`）免登录体验模式（与真实登录会话严格隔离）：

| 路径 | 视图 | 说明 |
| --- | --- | --- |
| `/login` | 登录与体验入口 | 已登录访问跳转 `/library`；提供免登录进入原声视频与合成面试体验入口 |
| `/library` | 私有媒体库 | 上传/筛选私有媒体、进入单场复盘；未知路径默认回落至此 |
| `/sessions/:mediaId` | 单场三栏复盘工作台 | 场次 / 回听与转写修订 / 题界、复盘报告、材料、练习与导出；播放器 sticky 同屏 |
| `/runs/:attemptId` | 单次运行追踪 | 只读运行时间线（owner 鉴权） |
| `/videos` | 投稿与学习卡 | 独立 MP3 或 MP4 草稿、讲解转写、站内搜索、限定时段问答、弹幕与手写学习卡（`VideoLearning.vue`） |
| `/watch/:videoId?t=3` | 观看或收听 | 支持时间分享、历史弹幕回补、评论分页与可选字幕。静态站按目录中的作品生成入口，保留构建时的子路径前缀 |
| `/community` | 学习社区广场 | 按分区筛选、16:9 精选焦点横幅、网格与「沉浸播放」双视图、点赞/收藏/关注/楼中楼评论与真实播放续播 |
| `/workbench` | 双栏联动工作台 | 左栏播放器 + 声波进度 + 实时弹幕舞台；右栏结构化报告（含练习 Diff、材料摘录抽屉、**面试缺口联动公开课飞轮**与增量复用披露）、实时弹幕、**L1+L2 两级证据核验**、分片上传与链接导入；课程模式内嵌原文检索、引用问答、**V38 双模式分章课程笔记**（本地抽取 / 可选受控模型模式、单章修订与 Markdown 导出）及间隔复习学习卡（双向回跳面试原题） |
| `/creator/watch` | 创作者评论值守 | 5 通道分流、安全守卫徽章、`MODEL_GENERATED / TEMPLATE_FALLBACK / MANUAL_EDITED` 来源标注、单条重拟、`J/K/A/I/Z` 快捷键、10 秒可撤销批处理与观众反馈报告 |
| `/traces` | Trace Studio 诊断台 | 运行列表、**预算三账/调用账本/Outbox 健康摘要**、**六阶段耗时瀑布图（缺失保持诚实“未记录”）**、结构化 span 时间线、上下文占比环形图、模型槽位/推理等级与实测首 Token/用量（`demoMode` 严守零网络请求） |

`mediaId` 与 `attemptId` 允许 `[A-Za-z0-9_-]{1,64}`。

## 目录结构

| 路径 | 职责 |
| --- | --- |
| `src/App.vue` | 应用壳、双主题顶栏、路由守卫、真实会话与 `?demo=1` 隔离、任务总览条与伴随助手挂载 |
| `src/router.js` | 9 条路由解析、`?demo=1` 构造与 `popstate` 监听 |
| `src/ReviewPanel.vue` / `MediaPlayer.vue` / `VideoLearning.vue` / `VideoQa.vue` / `LearningCards.vue` / `RunTrace.vue` | 单场复盘、受控播放器、公开视频、多轮视频问答、学习卡与单次运行追踪核心组件 |
| `src/components/` | 通用卡片、设置抽屉（`SettingsDrawer.vue`）与用户级 BYOK 模型凭据面板（`ByokCredentialsPanel.vue`，仅开放已接通槽位与旧密钥轮换提示） |
| `src/features/workbench/` | 双栏联动工作台（`DualPaneWorkbench.vue`、`CourseStudy.vue`、`CourseNotesPanel.vue`、`GapCourseLinksPanel.vue`、`LiveDanmuStage.vue`、`PracticeDiffPanel.vue`、`MaterialExcerptDrawer.vue`、`EvidenceDiagnostics.vue`、`UploadAndImportPanel.vue`、`TimelineTrack.vue`、`useCoursePlayback.js`） |
| `src/features/community/` | 学习社区广场（`CommunityHub.vue`、`CommentThread.vue`、`useDanmuStream.js` 实时 SSE 弹幕订阅、`watchHistoryThrottle.js` 15 秒播放进度节流） |
| `src/features/watch/` | 创作者评论值守收件箱与快捷键逻辑（`CommentWatchWorkbench.vue`、`useCommentWatch.js`） |
| `src/features/trace/` | Trace Studio 视图与上下文占比可视化（`TraceStudioView.vue`、`ContextDonut.vue`） |
| `src/features/assistant/` | 伴随助手（`CompanionAssistant.vue`）与宿主守卫个人记忆面板（`MemoryManagerPanel.vue`） |
| `src/features/tasks/` | 跨页活跃任务条与后台分离控制（`TaskOverviewBar.vue`、`useTaskOverview.js`） |
| `src/features/demo/` | 原声视频与键盘录音、合成面试、标签页内的模拟互动和顶部提示条（`demoData.js`、`DemoBanner.vue`） |
| `src/lib/` | 跨页共享纯函数：五态标签、导出（含 `course-notes-export.js`）、摘要、练习 Diff、弹幕轨道/幂等发送、错误码映射、SSE 重试退避、主题与 `pf-prefs` 偏好 |
| `src/ui/tokens.css` | **唯一**设计令牌源（Editorial 暖纸感亮色 / 高对比暗黑双套令牌、字号/间距/圆角/动效） |
| `public/media-auth-sw.js` | 同源 Service Worker 媒体鉴权注入 |

## 本地联调

```bash
npm run web:dev        # Vite，默认监听 127.0.0.1:5173
```

`/api` 由 Vite 代理到真实后端，可用环境变量覆盖目标地址：

```bash
PF_WEB_API_URL=http://127.0.0.1:18080 npm run web:dev
```

默认代理目标为 `http://127.0.0.1:18080`（`vite.config.js`）。后端未启动时，可通过 `/workbench?demo=1`、`/community?demo=1`、`/creator/watch?demo=1`、`/traces?demo=1` 无后端体验全部交互。

## 构建与生产接入

```bash
npm run web:build      # 产出 dist/web（index.html + 带哈希 assets + media-auth-sw.js）
```

`dist/web` 是纯静态产物。生产托管必须满足两点：

1. **SPA 回退**：所有 9 条前端路由的 HTML 导航均回退到 `index.html`，否则深链刷新会 404；
2. **`/api` 同源反代**：转发到 Java API（同源部署，Service Worker 才能拦截受控媒体与封面请求）。

本地静态托管验证命令（Node 内置 http，无额外依赖）：

```bash
node apps/web/dev/static-host.mjs --root dist/web --port 4190 --api http://127.0.0.1:18080
```

等价 Nginx 片段：

```nginx
server {
  listen 8080;
  root /srv/pitayaflow/dist/web;
  location /api/ { proxy_pass http://127.0.0.1:18080; proxy_set_header Host $host; }
  location / { try_files $uri $uri/ /index.html; }
  location = /media-auth-sw.js { add_header Cache-Control "no-cache"; }
}
```

## Service Worker 鉴权边界

`media-auth-sw.js` 仅拦截**同源 GET**，且严格匹配以下路径：

```text
/api/v1/media/{id}/(play|download)
/api/v1/videos/{id}/(play|cover)
```

- 令牌通过同源 `postMessage({type:'PF_TOKEN'})` 按 client ID 存在内存中，不写日志、不落盘、不跨标签共享；
- 进入 `?demo=1` 体验态或退出登录时主动清除令牌；无令牌返回 `401 login required`；
- SW 必须由同源根作用域（`/media-auth-sw.js`，scope `/`）提供，不要配置强缓存。

## 设计系统与可访问性

- 颜色、间距、字号、圆角、阴影与动效令牌集中在 `src/ui/tokens.css`，支持 `light` / `dark` / `system` 三态（解析后写显式 `data-theme`，防首屏闪烁）与统一 `pf-prefs` 设置抽屉；
- `prefers-reduced-motion` 启用时，弹幕舞台与交互动效降级为静态安全展示；
- 已覆盖 1440px 亮/暗桌面视口与 390px 移动视口的横向溢出与控制台零报错自检。

## 测试

```bash
npm run web:test       # Vitest 全部前端单测（路由、单场复盘、双栏联动、社区双视图、实时弹幕、练习 Diff、值守快捷键、Trace、SW 等）
npm run web:build      # 静态构建冒烟
npm run verify:quick   # 根目录离线全套门禁
```

## 已知边界

- 不引入 `vue-router`，全部 9 条路由集中在 `src/router.js`；
- 顶栏任务条当前为快照轮询，单场转写与实时弹幕流采用 SSE；
- 跨标签页偏好未接 `storage` 实时同步，需刷新对齐；
- 未覆盖 Firefox / Safari / 真机兼容验证，生产 CDN 静态托管形态未实测。


## S21 完整长片静态演示

发现页的「完整长片」入口按需加载索引，原有短作品继续保留并标明「片段」。长片播放复用双栏工作台；刷新 `/watch/lc-…` 时，静态构建会生成对应深链 HTML。自建服务仍使用原有后端播放和业务 API。

离线生成（不下载原片、不请求外部服务）：

```bash
node scripts/build_long_demo_index.mjs
node --test apps/web/src/lib/long-demo-generator.node-test.mjs
npx vitest run --config apps/web/vite.config.js apps/web/src/features/workbench/LongMediaExperience.test.js
npm run web:test
VITE_STATIC_DEMO=1 npm run web:build
```

生成器读取语料清单、互动文件与人设配置，以及离线探测、字幕和已就绪的 storyboard 产物。互动逐项调用 `scripts/check_corpus_interactions.py` 校验，缺失或不合格的条目列入 `demo-media-long/index.json` 的 `skipped` 并打印原因。静态目录 `apps/web/public/demo-media-long/` 不包含原片大文件与本机路径，只包含索引、字幕与可选缩略图；预算为 6 MiB，超预算优先删除 storyboard 页；普通生产构建会自动剥离 `demo-media/` 与 `demo-media-long/`。

时长优先取媒体探测结果；探测尚未就绪时，按同源字幕末尾加 30 秒估算，并以 `duration_origin: TRANSCRIPT_ESTIMATE` 和卡片「字幕估算」标明。`raw.seconds` 是下载耗时，不用于片长。播放取得媒体元数据后使用播放器实际时长。未知字幕来源不冒充出版方；机器转写、本机识别均显示「未经人工校对」。本机 Whisper 输出也会规范成同源 `<id>.<lang>.vtt`。

播放器直接用出版方的 `<source>` 列表选择编码，同源 `<track>` 支持字幕语言切换。搜索逐字稿每页最多 60 条；时间码、章节、弹幕和进度条共用 seek 入口，元数据到达前保留最新目标，旧时间事件不能覆盖新目标。章节分段与 storyboard 悬停预览沿原片时间轴定位；缺失或因预算舍弃的缩略图显示「暂无缩略图」。

原片失败时明确显示「出版方原片暂不可用」；仅有对应 `legacy_demo_id` 短片时回退并标为「片段预览」，同时切换到短片自己的时间轴与字幕。完整预写互动及观众人设均为演示数据，显示「预写演示互动」，不代表真实发言或原片事实。模板弹幕默认关闭；`enableTemplateDemo: true` 仅供显式测试。

静态模式以完整预写弹幕计算 60 桶密度；自建服务调用带 `sourceVersion` 的 `/api/v1/community/videos/{id}/danmu/density?buckets=60`，失败或版本不符时显示「局部估算」。评论与回复保留点赞、置顶和时间码跳转，超过 280 字折叠，可插入当前时间。音频使用原生 `<audio>`，支持章节、逐字稿和可选 Media Session，组件切换时释放系统媒体操作。

本轮验证属于离线单测与静态构建；未联网验证出版方的 CORS、Range、可达性、浏览器实际解码和系统锁屏控件。静态原片可用性取决于出版方与访问网络，不能把单测通过描述成线上流式播放已验收。
