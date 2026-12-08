# Ragent Next

本地优先的 Chat、知识工程（RAG）与 Agent 平台，同时作为 AI 辅助软件研发的研究项目。

**当前状态：v0.0.1 First Chat 已发布；v0.0.2 F-04 已合并，F-05 取消生命周期候选
正在独立审查。**
v0.0.1 以 `v0.0.1` Tag 和 GitHub Release 发布。F-04 增加服务端内存多轮会话、
成功历史、最小 Run、幂等、TTL、有界执行和新会话 UI；仍仅允许本地合成数据，不调用
真实模型或外部服务。F-05 候选增加独立 Cancel、Stop/Stopping、唯一终态竞争和实际
worker 退出后的容量恢复；尚未合并或发布。旧项目
`ragent-next-legacy` 独立保留，本项目不继承其代码、配置、历史或通过记录。

## 固定工具链

| 组件 | 版本 |
| --- | --- |
| Java | 21 |
| Maven Wrapper | 3.3.4 |
| Maven | 3.10.2 |
| Spring Boot / Spring MVC | 4.2.0 |
| Node.js | 24.22.3 LTS |
| npm | 11.19.1 |
| React | 19.3.1 |
| TypeScript | 7.0.2 |
| Vite | 8.4.1 |
| Vitest | 5.1.2 |
| Playwright | 1.65.2 |
| Playwright container Node | 26.14.0（官方镜像内置，仅测试 runner） |
| Spring Security | 7.2.0 |
| Nginx（非特权入口） | 1.30.6 |
| OSV-Scanner（CI 依赖漏洞检查） | 2.7.1 |

直接 npm 依赖使用精确版本，传递依赖由 `package-lock.json` 锁定。Maven Wrapper 固定 Maven 发行包及 SHA-256。CI 使用完整 SHA 固定 GitHub Actions。

## 本地 Fake Chat

构建并启动同源应用：

```powershell
docker compose up --build --detach --wait
```

打开 `http://127.0.0.1:8080`。宿主端口只绑定 loopback；应用容器仅位于 internal
网络，由 `cap_drop: ALL`、只读根文件系统、非 root 用户和
`no-new-privileges` 约束。

启动受控 canary，并验证 control 网络可达、Fake-only 网络拒绝、本地 Fake
仍可用：

```powershell
docker compose --profile verify up --detach --wait canary-target
docker compose --profile verify run --rm canary-control
docker compose --profile verify run --rm isolation-check
```

构建并在 internal 网络中运行完整后端测试、Playwright Node 和浏览器。浏览器
页面和 API 经实际 Nginx 入口 `proxy:8080`，不绕过 Nginx 直达应用：

```powershell
docker compose --profile verify build backend-test e2e
docker compose --profile verify run --rm backend-test
docker compose --profile verify run --rm e2e
```

依赖漏洞与许可检查由 CI 自动执行：OSV-Scanner 扫描 Maven POM 和 npm lockfile，
`npm audit --audit-level=high` 检查当前 npm 漏洞。MojoHaus
`license-maven-plugin` 2.10.1 解析 Maven 传递依赖许可，随后
`scripts/check-licenses.mjs` 用同一许可允许列表检查 npm lockfile 和 Maven 清单；
缺失许可、未知许可或不在允许列表的结果均使 CI 失败。依赖清单或扫描门禁变化时
必须重新运行，不沿用旧候选结果。

停止应用：

```powershell
docker compose --profile verify down
```

## Local Chat API 与上限

- `GET /api/chat/nonce` 返回 Spring Security CSRF header、参数名和 token。
- `POST /api/chat` 接收
  `{"conversationId":"UUID","runId":"UUID","newConversation":true,"message":"..."}`，
  返回 `text/event-stream`。
- `POST /api/chat/cancel` 接收
  `{"conversationId":"UUID","runId":"UUID"}`，返回取消竞争后的实际终态。
- SSE 以 `started` 开始，随后为带连续序号的 `chunk`，最终为一个 `done`、
  `cancelled` 或 `error`。Stop 使用独立请求，不先中止原流。
- 输入 trim 后最多 500 个 Unicode code point；请求体边界为 16 KiB，Spring 应用入口
  与 Nginx 均拒绝超限请求。
- Fake 输出最多 2,000 个 Unicode code point，并以最多 32 code point 的非空块传输；
  客户端累计最多读取 32 KiB。
- 服务端最多保存 32 个临时会话、每会话 20 个成功 Turn 和 40 个 Run；空闲 30 分钟
  后清理，最多 2 个全局 Fake worker，每会话 1 个执行槽且无等待队列。
- 页面刷新、新标签页或 New Chat 创建新会话；服务重启丢失全部聊天状态。
- 应用 deadline 为 10 秒；SSE emitter 和浏览器超时为 15 秒。
- 浏览器不自动重试；缺少 `done`、超时、空输出和协议错误均显示为不完整或失败。

## 测试命令

后端构建（PowerShell，不执行需要隔离网络的 JUnit）：

```powershell
cd backend
.\mvnw.cmd --batch-mode --no-transfer-progress -DskipTests package
```

前端依赖、检查与构建：

```powershell
cd frontend
npm ci
npm run lint
npm test
npm run build
```

Local Chat 候选验收使用 Compose `e2e` 服务执行 Playwright，页面和 API 都经过实际 Nginx
入口。官方 Playwright 镜像内置 Node 26.14.0 作为测试 runner；产品构建继续锁定
Node 24.22.3。Node runner、浏览器和测试代码都只连接 internal 网络；控制 canary
位于独立 edge 网络并使用固定 IP，避免把 DNS 失败误判为网络隔离。后端 JUnit 仅在
隔离 `backend-test` 服务中执行；纯前端 lint、Vitest 和构建按普通命令执行。

仅前端开发服务器（通过 Vite loopback proxy 转发 `/api`）：

```powershell
cd frontend
npm run dev
```

仓库秘密扫描由 CI 使用固定版本的 Gitleaks 对完整 Git 历史执行。容器镜像和
GitHub Actions 均以 digest/完整 SHA 固定。

## v0.0.1 可运行发布包方案

发布包由同一已验 app 镜像、固定 digest 的 Nginx 镜像、`compose.yaml`、
`proxy/nginx.conf`、README/LICENSE 和 SHA-256 清单组成；不包含源码构建或发布服务。
候选阶段可按以下标准 Docker 命令生成并实际运行验证：

```powershell
$version = '0.0.1'
$release = Join-Path $PWD "release/ragent-next-$version"
$env:RAGENT_VERSION = $version
docker compose build app
New-Item -ItemType Directory -Force $release | Out-Null
docker image save --output (Join-Path $release 'images.tar') `
  "ragent-next:$version" `
  'nginxinc/nginx-unprivileged@sha256:f5116ed4606f3eb015dd4a8e28cb9b351476dc0ad4bc6e9f93b19cec130cdf03'
Copy-Item compose.yaml, README.md, LICENSE -Destination $release
New-Item -ItemType Directory -Force (Join-Path $release 'proxy') | Out-Null
Copy-Item proxy/nginx.conf -Destination (Join-Path $release 'proxy')
$hash = (Get-FileHash (Join-Path $release 'images.tar') -Algorithm SHA256).Hash.ToLowerInvariant()
"$hash  images.tar" | Set-Content -Encoding ascii (Join-Path $release 'SHA256SUMS')
```

从发布包启动并停止：

```powershell
Set-Location release/ragent-next-0.0.1
docker load --input images.tar
$env:RAGENT_VERSION = '0.0.1'
docker compose up --pull never --no-build --detach --wait
docker compose down
```

启动后打开 `http://127.0.0.1:8080`，发送一条合成问题确认首段和完成状态。
Tag/Release 必须由维护者另行批准；发布时应上传同一镜像制品及其 SHA-256，不用
重新构建的不透明副本替代已验制品。

## 当前边界

- F-04 已提供浏览器临时多轮、成功历史、New Chat、幂等和内存 TTL。F-05 候选提供
  Stop/Stopping、Cancel API、唯一终态竞争和有界 worker 回收，正在独立审查。
- 会话不跨刷新、新标签页或服务重启恢复，也不提供多用户隔离或认证。
- 未建立数据库、真实模型 SDK、RAG 或 Agent 等未来模块。
- v0.0.1 Tag/Release 已完成；F-05 尚未合并或发布。发布不等于部署，也不构成生产
  运行或 SLA 承诺。

| 文档 | 权威职责 |
| --- | --- |
| [PRODUCT](docs/PRODUCT.md) | 产品目标、边界与研究方向 |
| [ROADMAP](docs/ROADMAP.md) | 版本交付、技术引入时机和验收 |
| [ARCHITECTURE](docs/ARCHITECTURE.md) | 当前架构与技术取舍 |
| [CHAT](docs/design/CHAT.md) | 首版 Chat 行为、安全及验收 |
| [DEVELOPMENT](docs/DEVELOPMENT.md) | 协作、授权、Git、测试及交付规则 |
| [AGENTS](AGENTS.md) | Codex 常驻规则及文档导航 |
