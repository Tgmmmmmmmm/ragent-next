# Ragent Next

本地优先的 Chat、知识工程（RAG）与 Agent 平台，同时作为 AI 辅助软件研发的研究项目。

**当前状态：F-02 Fake Chat 候选。** 浏览器、Spring MVC API、确定性 Fake 和 SSE 已形成完整纵向切片。当前仅允许本地合成数据，不调用真实模型或外部服务。旧项目 `ragent-next-legacy` 独立保留，本项目不继承其代码、配置、历史或通过记录。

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
| Spring Security | 7.2.0 |
| Nginx（非特权入口） | 1.30.6 |

直接 npm 依赖使用精确版本，传递依赖由 `package-lock.json` 锁定。Maven Wrapper 固定 Maven 发行包及 SHA-256。CI 使用完整 SHA 固定 GitHub Actions。

## 本地 Fake Chat

构建并启动同源应用：

```powershell
docker compose up --build --detach --wait
```

打开 `http://127.0.0.1:8080`。宿主端口只绑定 loopback；应用容器仅位于 internal
网络，由 `cap_drop: ALL`、只读根文件系统、非 root 用户和
`no-new-privileges` 约束。

验证外部 canary 被拒绝且本地 nonce endpoint 可用：

```powershell
docker compose --profile verify run --rm isolation-check
```

停止应用：

```powershell
docker compose down
```

## API 与上限

- `GET /api/chat/nonce` 返回 Spring Security CSRF header、参数名和 token。
- `POST /api/chat` 接收 `{"message":"..."}`，返回 `text/event-stream`。
- SSE 事件为 `chunk`、`done`、`error`。
- 输入 trim 后最多 500 个 Unicode code point；请求体边界为 16 KiB。
- Fake 输出最多 2,000 个 Unicode code point，最多 2 个并发流。
- 应用 deadline 为 10 秒；SSE emitter 和浏览器超时为 15 秒。
- 浏览器不自动重试；缺少 `done`、超时、空输出和协议错误均显示为不完整或失败。

## 测试命令

后端测试与构建（PowerShell）：

```powershell
cd backend
.\mvnw.cmd --batch-mode --no-transfer-progress verify
```

前端依赖、检查与构建：

```powershell
cd frontend
npm ci
npm run lint
npm test
npm run build
```

Fake Chat 运行后执行 Playwright 浏览器 E2E：

```powershell
cd frontend
npm run e2e
```

仅前端开发服务器（通过 Vite loopback proxy 转发 `/api`）：

```powershell
cd frontend
npm run dev
```

仓库秘密扫描由 CI 使用固定版本的 Gitleaks 对完整 Git 历史执行。容器镜像和
GitHub Actions 均以 digest/完整 SHA 固定。

## 当前边界

- F-02 仅提供一个浏览器一问一答的确定性 Fake Chat。
- 多轮、独立取消、持久历史和 Run/事件模型属于后续版本。
- 未建立数据库、真实模型 SDK、RAG 或 Agent 等未来模块。
- 未创建发布、Tag、部署或生产运行承诺。

| 文档 | 权威职责 |
| --- | --- |
| [PRODUCT](docs/PRODUCT.md) | 产品目标、边界与研究方向 |
| [ROADMAP](docs/ROADMAP.md) | 版本交付、技术引入时机和验收 |
| [ARCHITECTURE](docs/ARCHITECTURE.md) | 当前架构与技术取舍 |
| [CHAT](docs/design/CHAT.md) | 首版 Chat 行为、安全及验收 |
| [DEVELOPMENT](docs/DEVELOPMENT.md) | 协作、授权、Git、测试及交付规则 |
| [AGENTS](AGENTS.md) | Codex 常驻规则及文档导航 |
