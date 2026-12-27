# 贡献与本地验证指南

感谢关注 PitayaFlow！在提交 Pull Request 前，请遵循以下工程规范与验证流程。

## 开发环境要求

- **Node.js**：22+（推荐 24）
- **Java / Maven**：JDK 21（仓库自带 `services/backend/mvnw`）
- **Python**：3.10+（标准库运行全部离线评测与文档检查）
- **Docker**（运行真库集成与一键部署验证时需安装 Docker Compose v2）

## 常用验证命令

```bash
# 安装前端与运行时依赖
npm ci

# 1. 快速离线门禁（ESLint、Checkstyle、契约、前端单测、构建、TS 类型检查、Python 评测）
npm run verify:quick

# 2. Chrome MV3 扩展单元测试
npm run test:extension

# 3. 后端单元测试与架构守门（ArchUnit）
cd services/backend && ./mvnw test

# 4. 完整真库集成测试（需先启动 MySQL 8.4.13 + Redis 7.4 + MinIO，详见部署文档）
PF_VERIFY_REQUIRE=integration npm run verify:full
```

详细基础设施启动参数与环境变量见 [docs/runtime-readiness.md](docs/runtime-readiness.md)，整体分层边界见 [docs/architecture.md](docs/architecture.md)。

## 工程红线

1. **权限与证据不可绕过**：所有业务授权、版本校验、预算扣减与发布资格必须在 Java 后端完成；模型输出仅作为结构化草稿，不得决定用户身份或跳过校验。
2. **统一出网与防 SSRF**：新增后端 HTTP 调用必须复用 `OutboundHttpGateway`、`OutboundUrlGuard` 与 `DurableCallLedgerService`，严禁在业务代码中私建 `HttpClient`（受 `ArchitectureTest` 强制守护）。
3. **契约变更须显式定版**：修改复盘协议面 7 文件时，须运行 `node scripts/gen-task-prompt.mjs` 与 `node scripts/contract-version.mjs --accept --version <新版本>` 并附带配对回归验证。
4. **隐私与仓库清洁**：严禁提交 `.env`、真实密钥、真实录音、个人简历或大体积原始日志文件。
