# Ragent Next

本地优先的 Chat、知识工程（RAG）与 Agent 平台，同时作为 AI 辅助软件研发的研究项目。

**当前状态：F-01 最小初始化候选。** Java 后端和 React 前端可独立构建；Fake Chat 纵向切片尚未实现。旧项目 `ragent-next-legacy` 独立保留，本项目不继承其代码、配置、历史或通过记录。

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

直接 npm 依赖使用精确版本，传递依赖由 `package-lock.json` 锁定。Maven Wrapper 固定 Maven 发行包及 SHA-256。CI 使用完整 SHA 固定 GitHub Actions。

## 本地命令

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

前端开发服务器：

```powershell
cd frontend
npm run dev
```

仓库秘密扫描由 CI 使用固定版本的 Gitleaks 对完整 Git 历史执行。当前没有模型调用、数据库、Docker/Compose 运行、真实凭据或外部服务依赖。

## 当前边界

- F-01 只建立构建、测试、锁文件、秘密扫描基线，不实现用户功能。
- Fake Chat、SSE、本地访问防护和浏览器 E2E 属于 F-02，尚未开始。
- 未建立数据库、模型 SDK、Run 引擎、RAG 或 Agent 等未来模块。
- 未创建发布、Tag、部署或生产运行承诺。

| 文档 | 权威职责 |
| --- | --- |
| [PRODUCT](docs/PRODUCT.md) | 产品目标、边界与研究方向 |
| [ROADMAP](docs/ROADMAP.md) | 版本交付、技术引入时机和验收 |
| [ARCHITECTURE](docs/ARCHITECTURE.md) | 当前架构与技术取舍 |
| [CHAT](docs/design/CHAT.md) | 首版 Chat 行为、安全及验收 |
| [DEVELOPMENT](docs/DEVELOPMENT.md) | 协作、授权、Git、测试及交付规则 |
| [AGENTS](AGENTS.md) | Codex 常驻规则及文档导航 |
