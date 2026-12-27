<div align="center">

# PitayaFlow

面向求学者与求职者的音视频学习、证据问答与面试复盘平台。

以「可回听、有边界、能核验」的逐题面试复盘为核心，在同一多用户权限、证据与异步任务底座上连通**课程精读与学习飞轮、实时弹幕学习社区、创作者评论值守、多模态视觉管线与可观测 Agent 执行链**。

[![在线免登录体验](https://img.shields.io/badge/Live_Demo-GitHub_Pages-fb7299?style=flat-square)](https://05t1925.github.io/PitayaFlow/)
[![CI Verify](https://github.com/05T1925/PitayaFlow/actions/workflows/verify.yml/badge.svg)](https://github.com/05T1925/PitayaFlow/actions/workflows/verify.yml)
[![Pages Deploy](https://github.com/05T1925/PitayaFlow/actions/workflows/pages.yml/badge.svg)](https://github.com/05T1925/PitayaFlow/actions/workflows/pages.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-00aeec?style=flat-square)](LICENSE)

[在线零门槛体验](https://05t1925.github.io/PitayaFlow/) · [界面与架构预览](#界面与架构预览) · [核心能力](#核心能力) · [5 分钟一键启动](#5-分钟跨平台-docker-一键启动) · [实测与基准证据](#实测与基准证据) · [安全与诚实边界](#安全与诚实边界)

</div>

---

## 界面与架构预览

> 无需登录或部署即可直接在浏览器体验重构后的双强调清透工作台与发现广场：[打开 GitHub Pages 零登录墙演示站](https://05t1925.github.io/PitayaFlow/)（支持发现广场、统一双栏工作台、表达节奏雷达、创作者中心、UP 主空间与暗黑模式切换，严格零写请求）。

<p align="center">
  <img src="docs/assets/workbench-dual-track.svg" alt="PitayaFlow 双轨面试复盘与课程学习工作台" width="100%" />
</p>

<details>
<summary>展开查看：系统分层架构图与 Trace Studio 六阶段观测视图</summary>

<p align="center">
  <img src="docs/assets/architecture-overview.svg" alt="PitayaFlow 系统分层架构与控制权边界" width="100%" />
</p>

<p align="center">
  <img src="docs/assets/trace-studio-waterfall.svg" alt="PitayaFlow Trace Studio 六阶段瀑布与诚实观测指标" width="100%" />
</p>

</details>

---

## 核心能力

- **双轨逐题面试复盘（`question-review-18`）**：
  - **轨 A（确定性事实证据层）**：私有 `WAV / MP4 / MP3 / WebM / FLAC / OGG` 上传（流式 SHA-256 与 MinIO 无状态 5 MiB 断点续传、写前预登记与过期清理）、异步转写与无锁 SSE 增量续读、自动 `speaker_id` 预标（`AUTO_PRELABEL`）与一键草稿题界确认、服务端确定性五态派生（`未作答 / 待确认 / 明确表示未接触 / 回答过短 / 有作答`）、结构化 `covered_points` 精确锚定 `segment_id`、零模型消耗的**表达节奏与跨场薄弱点雷达**（语速 / 响应延迟 P50/P95 / `>200ms` 抢话重叠 / 逐轮节奏曲线 / 确定性 STAR 要素线索 / 零 N+1 纵向趋势 `trend_series` 与 `trend_deltas`）、V37 单题增量复用与 7 节同源纯文本导出。
  - **轨 B（显式标注 AI 质量诊断与教练层）**：单题 `quality_diagnosis` 诊断卡由单源协议编译进含 `## 不可信数据` 注入隔离的提示词并强制打标 `ai_label="AI_SUGGESTION"`；支持接入精准记忆召回与 KV Prefix Cache 排序的单题 4 轮模拟追问教练、零打分练习稿 LCS Diff、BM25 驱动的多轮指代消解真实伴随式助手（`POST /api/v1/companion/chat`）与 V36 面试缺口 → 公开课精准跳播学习飞轮。
- **120 分钟断点续跑课程管线、FFmpeg 9.1 关键帧持久化、全文检索与 L1 Tier A+ 证据引擎**：
  - 公开课程支持 **120 分钟上传探测、160 MiB 分片断点续传（MinIO 无状态暂存）与分段重叠转写 + MySQL `pf_pipeline_checkpoint` 崩溃断点续跑**；暴露 `POST /api/v1/videos/{id}/visual-index`、`GET /keyframes` 与 `GET /keyframes/{unitId}/image`，采用 **FFmpeg 9.1 `-fps_mode vfr -skip_frame nokey` + `showinfo` 精确 PTS** 与纯 JVM 64 位 dHash 去重，将关键帧 JPEG 缩略图持久化至 MinIO 并支持强 `ETag / 304 Not Modified` 及活跃引用保护。
  - 基于 **MySQL 8.4 原生 `FULLTEXT ngram` + Deferred Join + 15s 公开搜索 SingleFlight 缓存** 实现单库全局分组搜索与建议（`GET /api/v1/search`、`/search/suggest`，私有面试严格绕过缓存按 `owner_id` 直查）与共享 `LexicalTokenizer` Okapi BM25 + 本地/远端 RRF 混合召回；分章课程笔记支持列表与**时间戳思维导图**双视图；跨语言 **`evidence-rules-2`（Tier A+）** L1 确定性规则门（边界 **`92/92 = 100%`**、v1 72 题 **`93.06%`**、v2 120 题 **`95.83%`**，Java/Python 100% 同源一致）+ 可选 L2 反先验语义核验。
- **B 站影院级学习社区、彩色定位弹幕、跨节点 SSE 与四合一创作者中心**：
  - `OPEN / INVITE / ADMIN_ONLY` 可配置多用户注册、多管理员 RBAC（含最后管理员防降级保护）、**单 RTT Redis Lua 会话解析**、`token_epoch` 全端吊销、真 CIDR 可信代理限流与顶栏实时站内通知中心（`/api/v1/notifications`）。
  - B 站式亮/暗 4 层中性灰阶双主题（WCAG AA ≥4.5:1）、6 频道与「换一换」洗牌、卡片骨架屏、排序胶囊、右侧 Top 10 榜首缩略图「本周高能学习榜」、双层 5 项统计 UP 主空间（`/space/:userId`）；**真 B 站影院解剖结构播放器**（控制栏位于黑框底部、白色弹幕条独立紧贴其下、40 桶 SVG 高能进度条、真实缩略图胶片条、可折叠弹幕列表抽屉、`Space/F/D/?` 快捷键弹框、持久化一键三连与热度/点赞/UP 置顶评论区）与 **Redis Pub/Sub** 跨 API 实例实时弹幕 SSE；四合一创作者中心（`/creator`）聚合评论值守、投稿管理、Trace Studio 与多管理员权限管理。
- **缓存三防、纵深安全、工业可观测与三标签 `<video>` 扩展**：
  - Java 21 + Spring Boot 3.5.9 模块化单体（API / Worker 同制品分角色）、**Flyway V45 物化计数/关键帧/点赞表 + `CommunityReadCache` 缓存三防（SingleFlight 防击穿 + `__PF_404__` 空值哨兵防穿透 + `+20%` 随机 TTL 抖动防雪崩 + 单 RTT 批量失效）+ HTTP Gzip + 强 `ETag / 304`**、统一 `OutboundHttpGateway` 按需流式请求体 + IP 钉扎多地址回退、全子进程 `MediaProcessGuard` 并发信号量与最小环境变量白名单、MySQL 8.4 原生三账预算与孤立 `UNKNOWN` 自动对账、HKDF-SHA256 + AES-256-GCM 用户级 BYOK 密文托管、**18 项自定义 Micrometer Prometheus 业务指标家族** + >300ms 慢请求 MDC 日志 + `SECURITY.md` + `scripts/backup_restore.sh`、Nginx 反代模板，以及零打包三标签页 Chrome MV3 全站 `<video>` 伴随侧边栏扩展。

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

以下全部为本仓库可复现命令产出的实测结果（严格区分离线确定性、真设施集成、浏览器实测、单机容器烟雾压测与待自备密钥实跑项）：

| 验证维度 | 证据层级与环境 | 实测结果 | 可复现入口 / 报告 |
| :--- | :--- | :--- | :--- |
| **真库全栈集成** | 真实 Docker MySQL 8.4.13（Flyway **V1–V45**）+ Redis 7.4（缓存三防、Lua 鉴权与真 Pub/Sub）+ MinIO + FFmpeg 9.1 | **31/31 集成测试类、167/167 PASS**；Java 21 单测 **609 PASS**（含 9 条 ArchUnit 规则 + Checkstyle 0 违规）；`verify:full` **15 passed / 0 failed** | `PF_VERIFY_REQUIRE=integration npm run verify:full` |
| **S11 缓存三防与高并发基准** | 真实 Docker MySQL 8.4.13 + Redis 7.4 + MinIO（50 课程 / 12,000 片段 / 2,500 评论 / 3,000 弹幕，20 并发 × 200 请求） | SingleFlight 20 并发冷击穿合并 **`19/20`**；404 空值穿透 **`988 QPS`**；`search_suggest` **`3,804 QPS`**；`global_search` **`2,559 QPS` (3.27× vs S10)**；`feed_search` **`2,430 QPS` (2.90×)**；单 RTT Lua 鉴权 **`2,311 QPS`**；热度评论 **`2,189 QPS`**；**18 项** Prometheus 业务指标 | [s11-performance-and-eval-benchmark-2026-12-27.json](evals/reports/s11-performance-and-eval-benchmark-2026-12-27.json) |
| **真实开源音视频 FFmpeg 9.1 全链路** | 真实开源许可媒体本地实测（不入库）经真实后端 + FFmpeg 9.1 + MinIO | 50s 720p 视频 **`336.5ms`** 持久化 `5/5` 关键帧（真实 PTS `[23..40023]ms`）、缩略图 **`21,116 B → 304 (0 B)`**、`206 Range` **`437 QPS`**；32.8s 1080p 视频 **`337.5ms`** dHash `4→3` 去重、`206 Range 391 QPS`；6 格式 100% 精确 MIME 播放；58.87 MB 续传 `39.34 MB/s` | [s11-performance-and-eval-benchmark-2026-12-27.json](evals/reports/s11-performance-and-eval-benchmark-2026-12-27.json) · [s10-performance-benchmark-2026-12-27.json](evals/reports/s10-performance-benchmark-2026-12-27.json) |
| **前端构建、单测与实机 Chromium 巡检** | Vitest 5 + Vite 7 路由级懒加载 + 实机 Chromium（Desktop `1440×900` 浅/暗与 Mobile `390×844`） | **77 文件 / 461 用例 PASS**；Vite 1.01s 构建（0 循环块）；两轮实机浏览器全路由（含折叠弹幕抽屉、影院解剖与单行标签）**0 横向溢出 / 0 重叠 / 0 控制台错误** | `npm run web:test && npm run web:build` |
| **受控运行时与三标签扩展** | Node 24（固定 DSH 运行时 + 8 模型槽位 + Chrome MV3 三标签侧栏扩展） | 运行时与契约 **118 项（115 pass / 3 DSH-env skip）**；Chrome 扩展 **12/12 PASS**（含 16/48/128 PNG 品牌图标） | `npm run test:runtime && npm run test:extension` |
| **分层证据规则门（`evidence-rules-2`）** | 离线确定性评测（Java / Python 100% 同源规则，纳入 `verify:quick` 与 `EvidenceBoundarySuiteTest` 回归门） | 边界对抗 **`92/92 (100%)`**；72 题 v1 语义集 **`93.06%`**（Macro F1 `0.9302`）；**120 题多场景 v2 集 `95.83%`**（Java/Python **115/120 一致**，`multi_turn_trap` **`100%`**、`ocr_slide` **`100%`**） | [l1-v2-tier-a-plus-2026-12-27.json](evals/reports/l1-v2-tier-a-plus-2026-12-27.json) |
| **50 查询三路双语检索基准** | 离线确定性双语技术语料（40 文档含长转写干扰项 × 50 查询，`LIKE2` vs `BM25` vs `LocalHybrid RRF`） | `LIKE2` (`MRR@10 0.9067 / nDCG@10 0.9276`) → **`BM25` (`0.9367 / 0.9444`)** → **`LocalHybrid RRF` (`0.9367 / 0.9422`)**（Recall@5 均 `1.0000`） | [retrieval-three-way-2026-12-27.json](evals/reports/retrieval-three-way-2026-12-27.json) |
| **公平 E2 & 双轨配对** | 确定性契约配对（6 用例双轨 + 24 用例 E2 对称判分与精确 McNemar 检验） | 轨 A 引用准确率 **5/5**、伪造拦截 **6/6**、五态回归 **0%**；E2 24 用例含分页长转写与双侧 McNemar `HYBRID_ADAPTIVE_ROUTE` 裁决框架 | [dual-track-q15-vs-q16-paired-2026-12-27.json](evals/reports/dual-track-q15-vs-q16-paired-2026-12-27.json) |
| **单机容器烟雾压测** | `grafana/k6:0.55.0` 压测单机 Docker 轻量栈（8 VUs × 30s，认证/健康/社区读路径） | **8,052 HTTP 请求 / 266.36 req/s / 0.00% 错误率 / P50 0.80ms / P95 31.41ms**（非公网多副本写密集压测） | [k6-local-benchmark-2026-12-27.json](evals/reports/k6-local-benchmark-2026-12-27.json) · [压测说明](evals/load/README.md) |

---

## 技术栈与架构参考

- **前端与浏览器扩展**：Vue 3.5、Vite 7（路由级懒加载与零循环分包）、Vitest 5、原生 ESM Chrome MV3 扩展
- **业务后端**：Java 21、Spring Boot 3.5.9、Spring JDBC、Flyway（V1–V45）、Micrometer Prometheus（18 项业务指标家族）、ArchUnit
- **基础设施**：MySQL 8.4.13（`FULLTEXT ngram`）、Redis 7.4（会话 / Lua 限流 / 读穿缓存 / Pub/Sub 跨节点弹幕）、MinIO（对象存储与无状态分片暂存）、RocketMQ 5.3.4（可选 profile）、FFmpeg / ffprobe、Nginx 反代模板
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

- 公开与演示资产不含任何真实密钥、真实录音、逐字稿或个人信息；外部出网统一经 `OutboundUrlGuard` + IP 钉扎防 SSRF 与 DNS Rebinding，`pf_user_provider_key` 采用 HKDF-SHA256 + AES-256-GCM 密文托管。
- 本仓库清晰区分离线确定性验证、真设施集成验证、单机容器烟雾压测与**尚未在公开环境执行的付费外部模型 / 真实多岗位录音实测**：默认关闭的 L2 混合语义核验、课程笔记模型模式、直喂执行网关、隔离外链导入器（`pf.import.fetcher-enabled=false`）、远端视觉 OCR 端点与未接入运行时的 BYOK `EMBEDDING` / `ASR` 槽位均需操作者自备密钥与合规语料按需启用并实测验证。

## License

[MIT](LICENSE)
