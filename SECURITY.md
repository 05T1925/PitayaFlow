# 安全策略（Security Policy）

PitayaFlow 高度重视用户私有音视频资料、模型凭据（BYOK）与服务运行时安全。本文说明本项目受支持的安全防线、隐私边界与漏洞反馈方式。

## 受支持版本

| 版本 | 支持状态 | 说明 |
| :--- | :--- | :--- |
| v0.24.x | ✅ 积极维护 | 上一稳定发布线，包含安全修复与依赖升级 |
| v0.25.x / main | ✅ 积极维护 | 当前发布线，包含最新安全修复与防线加固 |
| <= v0.23.x | ⚠️ 仅作历史里程碑 | 请升级至当前发布线或 main |

## 核心安全防线与隐私边界

1. **私有面试资料与公共社区严格隔离**：
   - 所有私有音视频、转写逐字稿、面试复盘报告、个人记忆与私有学习卡均按 `owner_id` 在服务端强制鉴权，绝不进入公开搜索或公共社区响应（公开缓存切片严禁混入私有面试查询）。
   - 浏览器内播放与封面加载采用受控接口或同源 Service Worker 鉴权，私有对象存储桶不对外公开；公开视频撤回或换源升级后，关联异步任务接口自动屏蔽旧版回答/引用与线程标识（`result_withheld=true` / `VIDEO_WITHDRAWN` 或 `VIDEO_VERSION_CHANGED`），拒绝重放对应死信，撤回字幕流同步返回 404，并在撤回提交后按源版本经 Redis Pub/Sub 主动关闭跨实例旧版弹幕 SSE 连接（不误杀新发布版本房间）。
2. **用户级 BYOK 模型凭据密文托管**：
   - `pf_user_provider_key` 使用 **HKDF-SHA256** 派生密钥与 **AES-256-GCM**（绑定完整 AAD）落库，只写不回显明文；撤销时立即清空密文与端点。
   - 普通日志与 Trace Studio 经 `LogRedactor` 与 8 字段白名单脱敏，严禁打印原话逐字稿或凭据明文。
3. **防 SSRF 与 DNS Rebinding 纵深防护**：
   - 全部后端外部 HTTP 出网统一收口于 `OutboundHttpGateway` + `OutboundUrlGuard`，执行私有网段拦截与 **IP 钉扎（Pinned IP）多地址回退**，阻断 DNS Rebinding TOCTOU 攻击。
   - 所有媒体与受控运行时子进程（`ffmpeg` / `ffprobe` / Node Agent Runtime）执行**最小环境变量白名单**，阻断数据库、Redis、MinIO、Bootstrap 与 BYOK 主密钥向子进程透传。
4. **认证、限流与浏览器扩展最小权限**：
   - 支持 `OPEN / INVITE / ADMIN_ONLY` 多用户注册与多管理员 RBAC（含最后管理员防降级保护）、单 RTT Redis Lua 会话校验、`token_epoch` 全端吊销、真 CIDR 可信代理限流与统一 `SecurityHeadersFilter`。
   - Chrome MV3 扩展声明最小权限（无泛化 `host_permissions`），DOM 渲染严守纯 `textContent` 防 XSS。

## 自部署生产前置清单

生产部署前必须完成以下配置复核：

- 替换 PF_BOOTSTRAP_TOKEN 的默认占位值，并使用仅管理员可见的随机值。
- 将 /actuator/prometheus 仅开放给管理网络，或启用 Admin 鉴权后再暴露。
- 在生产配置中为 pf.cors.allowed-extension-ids 写入明确的扩展 ID 白名单，不使用宽泛匹配。
- 浏览器扩展保持按需授权的 optional_host_permissions。扩展默认将 Token 保存在会话级存储，只有用户主动勾选“记住登录”才写入本机持久存储。

## 报告安全漏洞

如发现任何安全隐患（例如越权访问、SSRF 绕过、凭据泄漏、XSS 或依赖高危 CVE），**请勿直接公开提交含利用细节的 Issue**。

请通过以下受控渠道私下反馈：

1. 在 GitHub 仓库的 **Security → Advisories → Report a vulnerability** 提交私密漏洞报告（推荐）；
2. 报告请尽量包含：受影响的模块或接口路径、复现步骤或最小 PoC、潜在安全影响评估与建议修复思路。

我们将在收到报告后的 **72 小时内** 确认受理，并在完成修复与回归验证后同步致谢与发布补丁版本。
