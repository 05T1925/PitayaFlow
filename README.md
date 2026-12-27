<div align="center">

# PitayaFlow

面向求学者与求职者的音视频学习、证据问答与面试复盘平台。

以「可回听、有边界、能核验」的逐题面试复盘为核心，在同一多用户权限、证据与异步任务底座上连通**课程精读与学习飞轮、实时弹幕学习社区、创作者评论值守与可观测 Agent 执行链**。

[![在线免登录体验](https://img.shields.io/badge/Live_Demo-GitHub_Pages-2563eb?style=flat-square)](https://05t1925.github.io/PitayaFlow/demo.html)
[![CI Verify](https://github.com/05T1925/PitayaFlow/actions/workflows/verify.yml/badge.svg)](https://github.com/05T1925/PitayaFlow/actions/workflows/verify.yml)
[![Pages Deploy](https://github.com/05T1925/PitayaFlow/actions/workflows/pages.yml/badge.svg)](https://github.com/05T1925/PitayaFlow/actions/workflows/pages.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-0f766e?style=flat-square)](LICENSE)

[在线体验](https://05t1925.github.io/PitayaFlow/demo.html) · [界面与架构预览](#界面与架构预览) · [核心能力](#核心能力) · [5 分钟一键启动](#5-分钟跨平台-docker-一键启动) · [实测与基准证据](#实测与基准证据) · [安全与诚实边界](#安全与诚实边界)

</div>

---

## 界面与架构预览

> 无需登录或部署即可直接在浏览器体验合成样本工作台：[打开 GitHub Pages 免登录演示站（`/workbench?demo=1`）](https://05t1925.github.io/PitayaFlow/demo.html)（同时支持社区、评论值守与 Trace Studio 演示路由，严格零写请求）。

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
  - **轨 A（确定性事实证据层）**：私有 WAV / MP4 上传（流式 SHA-256 与 5 MiB 断点续传、写前预登记与过期清理）、单声道降混异步转写与无锁 SSE 增量续读、自动 `speaker_id` 预标（`AUTO_PRELABEL`）与一键草稿题界确认、服务端确定性五态派生（`未作答 / 待确认 / 明确表示未接触 / 回答过短 / 有作答`）、结构化 `covered_points` 精确锚定 `segment_id` 与原文接地校验、V37 单题增量复用（只读预览零行锁）、7 节同源纯文本导出（Web 与导出文案单源一致）。
  - **轨 B（显式标注 AI 质量诊断与教练层）**：单题 `quality_diagnosis` 诊断卡（考察意图、答偏提示、技术风险、STAR 缺口与分档）由单源协议自动编译进含 `## 不可信数据` 注入隔离的提示词并由服务端强制打标 `ai_label="AI_SUGGESTION"` 与免责提示；支持接入个人记忆召回的单题 4 轮模拟追问教练与零打分练习稿 LCS Diff；V36 跨场景飞轮将面试缺口一键关联公开课讲解片段并沉淀间隔复习卡。
- **课程精读、BM25+向量混合检索与双模式课程笔记**：
  - 公开视频发布与讲解转写、讲解后自动构建向量索引（OpenAI 兼容远端向量支持 32 条分批与真实用量入账，未配置诚实退回本地 256 维 N-gram 词法）与 Okapi BM25 + RRF 混合检索；带引用硬门的多轮视频问答；分章课程笔记（`EXTRACTIVE_LOCAL` 默认 + 可选 `MODEL_GENERATED` 8 项引文硬门、L1 矛盾过滤与失败无损回退）；L1 确定性规则（88.89%）+ L2 可选反先验语义核验流水线（严禁 L2 越权升格 `SUPPORTED`）。
- **多用户认证、学习社区与创作者评论值守**：
  - `OPEN / INVITE / ADMIN_ONLY` 可配置多用户注册、原子邀请码、`token_epoch` 全端登出吊销、密码修改与管理员禁用、可信代理感知的 IP + 用户名组合限流，严格隔离私有面试资料与公共社区。
  - 6 频道学习社区与双视图浏览、版本绑定续播、幂等弹幕写入与带全局订阅上限（2,048）的房间微批 SSE 广播；创作者评论值守安全守卫（防注入/短链/引流）、透明来源拟稿与 10 秒可撤销批处理。
- **纵深安全、可观测运行时与全站 `<video>` 扩展**：
  - Java 21 + Spring Boot 3.5.9 模块化单体（API / Worker 同制品分角色）、统一 `OutboundHttpGateway` 单次 DNS 解析 + 泛型 `Flow.Subscription` IP 钉扎彻底消除 DNS Rebinding TOCTOU、全子进程最小环境变量白名单、MySQL 8.4 原生三账预算与持久调用账本、HKDF-SHA256 + AES-256-GCM 用户级 BYOK 密文托管、Flyway V41 真实 `NULL` 观测指标（未上报用量与上限收缩绝不伪造 `0`/`false`）、`X-Request-Id` MDC 全链路日志、优雅停机、Nginx SSE 反代参考模板，以及零打包 Chrome MV3 全站 `<video>` 伴随时间戳笔记侧边栏扩展。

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

- **直接在线体验**：访问 [https://05t1925.github.io/PitayaFlow/demo.html](https://05t1925.github.io/PitayaFlow/demo.html)
- **或本地启动前端**：
  ```bash
  npm ci
  npm run web:dev
  # 访问 http://127.0.0.1:5173/workbench?demo=1
  ```

---

## 实测与基准证据

以下全部为本仓库可复现命令产出的实测结果（严格区分离线确定性、真设施集成、单机容器烟雾压测与待自备密钥实跑项）：

| 验证维度 | 证据层级与环境 | 实测结果 | 可复现入口 / 报告 |
| :--- | :--- | :--- | :--- |
| **真库全栈集成** | 真实 MySQL 8.4.13（Flyway **V1–V41**）+ Redis 7.4 Lua + MinIO | **28/28 集成测试类、164/164 PASS**；Java 单测 **577 PASS**（含 ArchUnit 规则与 IP 钉扎/MDC 测试）；`verify:full` **15 passed / 0 failed** | `PF_VERIFY_REQUIRE=integration npm run verify:full` |
| **前端构建与单测** | Vitest 5 + Vite 7 `manualChunks` 代码分割 | **74 文件 / 450 用例 PASS**；首屏 JS 主入口由 `568.69 kB` 压至 **`92.95 kB`**（gzip **`32.26 kB`**，**-83.7%**，0 告警） | `npm run web:test && npm run web:build` |
| **受控运行时与扩展** | Node 24（固定 DSH 运行时 + 8 模型槽位 + Chrome MV3 扩展） | 运行时与契约 **118 项（115 pass / 3 DSH-env skip）**；Chrome 扩展 **12/12 PASS** | `npm run test:runtime && npm run test:extension` |
| **L1 证据规则门** | 离线确定性评测（Java / Python 同源规则，纳入 `verify:quick` 回归门） | 边界对抗 **82/82 (100%)**；72 题平衡语义集 **65.28% → 88.89%**（`64/72`，Macro F1 **`0.8870`**，`SUPPORTED` 召回 100% / 精确率 `77.42%`，`CONTRADICTED` 精确率 100%，L2 上限解锁至 `72/72`） | [l1-hardening-baseline-2026-12-27.json](evals/reports/l1-hardening-baseline-2026-12-27.json) |
| **双轨复盘配对对比** | 确定性契约配对（6 用例，`provider_calls=0`） | 轨 A 引用准确率 **5/5**、伪造拦截 **6/6**、五态回归 **0%**；轨 B 确界步数 **2.17 → 1**、结构锚定与 `AI_SUGGESTION` 标注 **100%** | [dual-track-q15-vs-q16-paired-2026-12-27.json](evals/reports/dual-track-q15-vs-q16-paired-2026-12-27.json) |
| **单机容器烟雾压测** | `grafana/k6:0.55.0` 压测单机 Docker 轻量栈（8 VUs × 30s，认证/健康/社区读路径） | **8,052 HTTP 请求 / 266.36 req/s / 0.00% 错误率 / P50 0.80ms / P95 31.41ms**（非公网多副本写密集压测） | [k6-local-benchmark-2026-12-27.json](evals/reports/k6-local-benchmark-2026-12-27.json) · [压测说明](evals/load/README.md) |

---

## 技术栈与架构参考

- **前端与浏览器扩展**：Vue 3.5、Vite 7（`manualChunks` 分包）、Vitest 5、原生 ESM Chrome MV3 扩展
- **业务后端**：Java 21、Spring Boot 3.5.9、Spring JDBC、Flyway（V1–V41）、ArchUnit
- **基础设施**：MySQL 8.4.13、Redis 7.4、MinIO、RocketMQ 5.3.4（可选 profile）、FFmpeg / ffprobe、Nginx 反代模板
- **Agent 运行时与设计参考**：
  - **DeepSeek Harness（DSH）**：作为当前受控 Agent 外部运行依赖（固定提交 `ce7073d5`），以独占子进程、临时隔离 Home 与单场景单只读工具白名单接入；同时预建了默认关闭的进程内 `DirectFeedExecutionGateway` 与 12 用例固定分母 E2 配对评测框架，供操作者凭真实模型数据客观裁决是否切换至进程内网关。
  - **pi**：借鉴其「原始证据 / 工作上下文 / 模型消息」三层分离原则与持久意图 / 未知状态（`UNKNOWN`）容错思想，并结合 MySQL 原生事务落地三账成本与调用账本。
  - **Hermes**：借鉴其显式调用方 Scope 隔离、带提交资格复验的上下文压缩思路及稳健前缀约束（本仓不引入 Python 第二运行时，也不允许模型自动安装运行时 Skill）。

## 架构与文档导航

- 系统分层与控制权边界：[docs/architecture.md](docs/architecture.md)
- 产品功能与使用闭环：[docs/features.md](docs/features.md)
- 容器部署、生产反代与本地验证指南：[docs/runtime-readiness.md](docs/runtime-readiness.md)
- Docker 编排、环境变量与 Nginx 模板：[docker-compose.yml](docker-compose.yml) · [.env.example](.env.example) · [deploy/nginx/pitayaflow.example.conf](deploy/nginx/pitayaflow.example.conf)
- 贡献与验证规范：[CONTRIBUTING.md](CONTRIBUTING.md)

## 安全与诚实边界

- **零密钥入库**：`.env.example` 与 `deploy/s1-01/.env.example` 仅含本地开发占位值；请勿向非受控公网实例上传真实敏感录音或个人简历。
- **权限与证据隔离**：私有面试录音、转写、背景材料与复盘报告严格绑定 `owner_id`，绝不向公共社区泄露；弹幕与评论代表观众观点，不作为权威课程知识事实。
- **待自备供应商凭据实跑项**：付费真模型对照（72 题 L2 语义核验、E2 12 用例直喂网关 vs 固定 DSH 子进程配对对照）及真实多场录音端到端复盘需操作者自备模型与 ASR 密钥后在本地触发（详见 `evals/evidence/run_l2_live.py`、`evals/experiments/run_e2_live.py` 与 [docs/runtime-readiness.md](docs/runtime-readiness.md)）；L2 语义核验、受控模型课程笔记与直喂网关默认关闭。
- **其他已知工程边界**：单段音频转写硬限 40 分钟（已启用单声道 16 kHz 降混保护 160 MiB 上限；120 分钟分段规划当前为只读接口）、外链导入默认未内置生产抓取器、实时弹幕房间为单实例内存广播（全局上限 2,048 订阅者）、BYOK 的 `EMBEDDING` / `ASR` 槽位显式标注为暂未接入运行时。

## 许可证

本项目采用 [MIT 许可证](LICENSE)。
