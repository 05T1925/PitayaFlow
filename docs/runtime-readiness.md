# 容器部署与本地验证指南

> 架构说明见 [architecture.md](architecture.md)，产品功能见 [features.md](features.md)。

## 1. 跨平台 Docker 一键启动（推荐）

支持 macOS（arm64 / x64）、Linux 与 Windows（WSL2）。

### 轻量模式（默认，无需 RocketMQ）

> 当 `PF_MQ_ENABLED=false` 时，后端通过 `MessagingImportFilter` 自动跳过 RocketMQ 生产者自动配置，不会启动空闲客户端；回环对象存储默认启用一次可关闭的只读预热探测（`PF_MINIO_WARM_PLAYBACK=false` 可禁用）；HTTP 播放短/长并发池可通过 `pf.playback.seek-workers`（默认 8）与 `pf.playback.stream-workers`（默认 16）在 `1..256` 间按实例调整。

```bash
cp .env.example .env
docker compose up -d --build
```

服务就绪后检查健康端点：

```bash
curl -fsS http://127.0.0.1:18080/actuator/health
curl -fsS http://127.0.0.1:18080/api/v1/auth/config
```

浏览器打开 `http://127.0.0.1:18080` 即可按 `PF_AUTH_REGISTRATION_MODE`（默认 `OPEN`，支持 `INVITE` / `ADMIN_ONLY`）注册并登录。

### 全栈队列模式（启用 RocketMQ 5.3.4）

```bash
PF_MQ_ENABLED=true PF_SPRING_AUTOCONFIGURE_EXCLUDE= docker compose --profile mq up -d --build
```

### 一键灌入 20 部开源真实原声演示数据（可选，仅手动执行）

服务启动并注册账号后，可手动执行零第三方依赖的幂等种子脚本，依据单源清单 `apps/web/public/demo-media/catalog.json`（完整开源版权与 SHA-256 见 `ATTRIBUTION.json`）将 20 部 100% 音画真同步的公开技术演讲与开源实片、108 条英中双语字幕、118 条 UUID5 弹幕、180 条楼中楼评论与 73 秒三人面试对话音频灌入本地实例（可选 `--comment-accounts` 传入多社区账号池严格遵守每分钟防刷限流；重复执行自动幂等跳过，绝不在应用启动时自动触发）：

```bash
python3 scripts/seed_multimodal_demo.py \
  --api-base http://127.0.0.1:18080 \
  --username <your_username> \
  --password <your_password>
```

### 停止与清理

```bash
# 保留数据停止
docker compose down

# 彻底清理容器与测试卷
docker compose down -v
```

> **提示**：如在受限网络环境构建镜像，可通过环境变量传入镜像源（不写死仓库配置）：
> `NPM_REGISTRY=... NODE_DIST_BASE=... MAVEN_MIRROR_URL=... docker compose build`

## 2. 源码开发与离线验证

```bash
npm ci

# 启动免登录前端体验（合成数据，不需数据库）
npm run web:dev
# 访问 http://127.0.0.1:5173/?demo=1

# 离线快速验证（Lint + 契约 + 前端单测 + 构建 + TypeScript + Python 评测）
npm run verify:quick

# Chrome MV3 扩展单测
npm run test:extension

# Java 后端单测与 ArchUnit 架构守门（需 Java 21）
cd services/backend && ./mvnw test
```

## 3. 完整真库集成测试（MySQL 8.4.13 V1–V58 + Redis 7.4 + MinIO）

> 注意：设置 `PF_VERIFY_REQUIRE=integration` 时会强制探测 MySQL、MinIO 与 Redis，任一不可达直接 `FAIL` 而非静默 `SKIP`；共覆盖 **49 类 / 255 项**真实基础设施集成测试（Surefire 汇总 **187 类 926 项**：908 执行通过、18 条件跳过、0 失败；固定内核 7 项另跑通过；ArchUnit 与 Checkstyle 0 违规；另可通过环境变量 `PF_CACHE_READ_THROUGH_ENABLED=false` 秒级降级版本化 Redis 读穿缓存直读数据库）。

使用根目录 `docker-compose.yml`（或 `deploy/s1-01/compose.yml`）启动隔离基础设施，随后执行强制集成校验：

```bash
export PF_DB_ROOT_PASSWORD="local-dev-root-password"
export PF_DB_PASSWORD="local-dev-app-password"
export PF_REDIS_PASSWORD="local-dev-redis-password"
export PF_MINIO_ACCESS_KEY="localdevminio"
export PF_MINIO_SECRET_KEY="localdevminiosecret"
export PF_MINIO_BUCKET="pf-s1-private"
export PF_DB_PORT=23306 PF_REDIS_PORT=26379 PF_MINIO_PORT=29000 PF_MINIO_CONSOLE_PORT=29001
export PF_DB_URL="jdbc:mysql://127.0.0.1:${PF_DB_PORT}/pitayaflow?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true"
export PF_REDIS_HOST="127.0.0.1"
export PF_MINIO_ENDPOINT="http://127.0.0.1:${PF_MINIO_PORT}"

docker compose -p pf-it -f deploy/s1-01/compose.yml up -d --wait
PF_VERIFY_REQUIRE=integration npm run verify:full
docker compose -p pf-it -f deploy/s1-01/compose.yml down -v
```

## 4. 生产反向代理、并发压测与可选真模型评测

- **Nginx TLS 与 SSE 反代参考**：生产公网部署请参考 `deploy/nginx/pitayaflow.example.conf`（关闭 SSE 路径 `proxy_buffering`、禁用公网访问 `/internal/agent/`、透传 `X-Request-Id` 与可信代理转发头并配置 `PF_AUTH_TRUST_FORWARDED_HEADERS=true` + `PF_AUTH_TRUSTED_PROXIES`）。
- **k6 单机容器烟雾压测**：在运行中的 Docker 轻量栈执行（Linux 可用 `--network host`；macOS Docker Desktop 需使用 `host.docker.internal` 并将目标端口指向宿主机）：
  ```bash
  # Linux
  docker run --rm --network host \
    -v "$PWD/evals/load:/load:ro" \
    grafana/k6:0.55.0 run /load/pitayaflow-smoke-load.js
  # macOS Docker Desktop
  docker run --rm --add-host=host.docker.internal:host-gateway \
    -e PF_BASE_URL=http://host.docker.internal:18080 \
    -v "$PWD/evals/load:/load:ro" \
    grafana/k6:0.55.0 run /load/pitayaflow-smoke-load.js
  ```
- **真模型 L2 / E2 对照评测**（需自备模型 API Key，默认离线不发起任何付费外网请求；E2 含 **24 个双场景用例**与精确双侧 McNemar 检验）：
  - `python3 evals/evidence/run_l2_live.py --help`
  - `python3 evals/experiments/run_e2_live.py --help`
