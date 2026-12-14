# Ragent Next

本地优先的 Chat、知识工程（RAG）与 Agent 平台，同时作为 AI 辅助软件研发的研究项目。
以 [nageoffer/ragent](https://github.com/nageoffer/ragent) 为主要业务与架构参考，在独立代码库中渐进重构与重新实现，不追求逐功能兼容。产品范围和取舍见 [PRODUCT](docs/PRODUCT.md)。

**当前状态：v0.0.1、v0.0.2、v0.1.0 与 v0.2.0 已发布；F-01–F-16 DONE，
F-17 CANDIDATE READY（未 Release）。**
v0.0.1 以 `v0.0.1` Tag 和 GitHub Release 发布。F-04 增加服务端内存多轮会话、
成功历史、最小 Run、幂等、TTL、有界执行和新会话 UI；仍仅允许本地合成数据，不调用
真实模型或外部服务。F-05 增加独立 Cancel、Stop/Stopping、唯一终态竞争和实际
worker 退出后的容量恢复。F-06 完成版本验收和可运行发布包证据；`v0.0.2` Tag 和
GitHub Release 已发布，发布源码为 `28b0088781d08938257284d9d593d25d57c5b21d`，
尚未部署。v0.1.0 已确定 WebClient + Reactor Netty 为唯一技术路径；F-07 已通过独立审查
并从 main `c6e405407420a0cc68768c26272f5da6d3d18945` 合并。F-08 已实现 Fake、Stub、显式
Live 配置、固定合成 fixture、保守调用预算和模式/usage UI；F-08 已从 main
`9e087f2684295532ba25dd42560df4c5126798ee` 合并并 DONE。v0.1.0 从 main
`06e00c2e7e1a95000f4495728e48ec1794f240a0` 正式发布，Tag/Release 为 `v0.1.0`；
受控 Live 与平台记录已确认，实际账单金额保持 `UNCONFIRMED`。旧项目
`ragent-next-legacy` 独立保留，本项目不继承其代码、配置、历史或通过记录。
v0.2.0 Reliable Chat 第五轮最终设计审批稿 Rev.1 已获维护者批准。F-10 已通过
PR #27 合并到 main `1ce5d7729d0abb7f23411c9ac0f8a62fe14113e7`，提供 Spring
Security Session 认证、PostgreSQL、账户隔离、持久会话/历史与刷新/重启恢复。
F-11 已通过 PR #29 合并到 main `b5ce4fdc79df6910a00c9e974a8140db858f1421`，
提供持久 Attempt、预算预留/结算、T1–T4、单实例保护和启动恢复。F-12 已通过 PR #31
合并到 main `311e00b85c3c5a26ffcf7c12dcea2efee15698ec`（squash merge），提供产品授权、
自由文本、安全 Markdown、重命名、资源参数、模式隔离、V5 迁移和备份恢复；Issue #30 已关闭。
默认模式仍为 Fake，F-13 专项 Live 验收已完成并附独立审查。v0.2.0 已从 main
`dd85adbd0adddb3f307f1bf4dc9dc3a60611f4f3` 正式发布：PR #33 已合并，REL-01–12 PASS，
发布后 CI `48923769004` 5/5 PASS，独立复审无阻断；发布未部署。专项 Live Grant 已撤销、
Key 已删除、Live 出站已关闭，供应商实际账单保持 `UNCONFIRMED`。v0.3.0 Basic RAG
第六轮设计 Rev.1 已获维护者批准（`ROUND_6_DESIGN_APPROVED`）：F-14–F-16 已合并 DONE，
pgvector 与 Ollama 已完成实际准入；F-17D 候选矩阵 RAG-01–12 已闭合，等待聚焦 PR、
完整 CI、合并与发布审批。
详见 [ROADMAP](docs/ROADMAP.md)、[CHAT](docs/design/CHAT.md) 与
[RAG](docs/design/RAG.md)。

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
| PostgreSQL + pgvector | 17 + 1.0.0（镜像 digest 固定） |
| Flyway | 12.11.0 |
| Testcontainers | 1.21.3 |
| ArchUnit | 1.4.1 |
| Nginx（非特权入口） | 1.30.6 |
| CycloneDX Maven Plugin | 2.9.1 |
| Maven Dependency Plugin | 3.9.0 |
| OSV-Scanner（固定 action image） | 2.3.1 |

直接 npm 依赖使用精确版本，传递依赖由 `package-lock.json` 锁定。Maven Wrapper 固定 Maven 发行包及 SHA-256。CI 使用完整 SHA 固定 GitHub Actions。

## v0.1.0 状态与边界

v0.0.2 Local Chat 的 Fake-only 能力已经发布。v0.1.0 Minimal Chat 在该契约上
增加一个受控真实 Provider，用于本地、合成数据的人工演示；正式版本仍须具备 Stub 契约、
实际有界 Live 证据和适用回归。上述门禁已通过，正式 Release 为
[v0.1.0](https://github.com/Tgmmmmmmmm/ragent-next/releases/tag/v0.1.0)。

当前默认模式仍为 Fake。F-08 使用同一 ChatService、Store、Run 和 SSE 生命周期提供
Stub 与 fail-closed Live 配置；Stub 通过真实 HTTP 和 Nginx 验证协议、取消及物理请求
预算。F-09 将唯一 Live Provider 固定为 DeepSeek：`https://api.deepseek.com/chat/completions`、
模型 `deepseek-flash`、关闭 thinking。费用按官方高峰期非缓存费率估算，不要求精确
tokenizer 或供应商内部协议开销证明。外部受限出口、只读 secret 和具体 Live grant 仍
须每次单独授权。实际 Live 的平台记录与 usage 已确认，供应商账单金额未确认。详细行为、
安全、资源和验收合同见
[CHAT](docs/design/CHAT.md)，阶段、门禁和
[F-07 决策证据](docs/F-07-ADMISSION.md) 见路线文档。

## v0.2.0 与 v0.3.0 状态

v0.2.0 Reliable Chat 已正式发布：[Release](https://github.com/Tgmmmmmmmm/ragent-next/releases/tag/v0.2.0)
与附注 Tag `v0.2.0` 均指向 main `dd85adbd0adddb3f307f1bf4dc9dc3a60611f4f3`。REL-01–12
PASS，发布后 CI `48923769004` 5/5 PASS，独立复审无阻断；发布制品与哈希清单随 Release
提供（交接记录中的镜像/制品 digest 仅为截断标识，完整值以发布资产为准）。发布不等于
部署；专项 Live Grant 已撤销，默认模式恢复为 Fake。

v0.3.0 Basic RAG 第六轮设计 Rev.1 已获维护者批准：已同步产品范围、D1–D10、RAG-01–12
验收、最小技术准入、候选参数与 F-14–F-17。pgvector 与 Ollama 已完成 F-14/F-15
实际准入；F-15 已合并到 main `4c96f62ca457fb776d5d95148808dc426ee8160b`，F-16
已通过 PR #39 合并并 DONE；F-17 已从 `origin/main`
`0c241b439281da7baebd38a2d05d4477733e2fd7` 启动，Issue #41 当前为候选交付。
F-17D 的 RAG-01–12 候选证据已闭合，发布仍待 PR、CI 和维护者审批，合同见
[RAG](docs/design/RAG.md)。

main `546a2b983936c0dcc1bb73f4a168412a5a605c21` 已包含 F-14 Knowledge Foundation
（PR #35）；源分支 `feat/f14-knowledge-foundation` 保留用于回退。RAG-01–03 已随
F-17D 候选矩阵闭合；精确证据见 [F-17 EVIDENCE](docs/F-17-EVIDENCE.md)，F-14
技术准入见 [F-14 ADMISSION](docs/F-14-ADMISSION.md)。

## 本地 Fake Chat（默认）

构建并启动同源应用：

```powershell
docker compose up --build --detach --wait
```

首次启动先创建本地演示账户（仅合成口令）：

```powershell
docker compose --profile verify run --rm account-init
```

打开 `http://127.0.0.1:8080`，使用 `e2e-user` / `synthetic-e2e-password` 登录。
宿主端口只绑定 loopback；应用和 PostgreSQL 容器仅位于 internal 网络，应用由
`cap_drop: ALL`、只读根文件系统、非 root 用户和 `no-new-privileges` 约束。
PostgreSQL 数据保存在 Compose 命名卷中，`docker compose down` 保留数据；
`docker compose down -v` 会删除该卷及全部本地聊天数据。

本地账户由受控维护命令创建、禁用或重置口令（不在 Web 暴露管理后台）。命令读取
`RAGENT_MAINTENANCE_PASSWORD`，口令须为 12–128 字符且不会写入数据库明文：

```powershell
$env:RAGENT_MAINTENANCE_PASSWORD = 'synthetic-local-password'
docker compose --profile verify run --rm -e RAGENT_MAINTENANCE_PASSWORD `
  account-init --spring.profiles.active=maintenance `
  --spring.main.web-application-type=none `
  --app.maintenance.command=create-account --app.maintenance.username=alice
```

将 `create-account` 替换为 `disable-account`（无需口令）或 `reset-password` 即可
维护已有账户。`ensure-account` 用于可重复的合成演示初始化。维护进程不执行迁移或
全局 Run 恢复；先启动 Web 应用完成迁移，再执行维护命令。

Web 实例正常停止时会先关闭业务准入、取消并等待执行及 transport 退出；只有确认
worker 记账完成后才清除自身持久占用并释放 advisory lock。进程崩溃、数据库/锁连接
中断或无法确认收尾时，占用标记 `ragent_runtime.instance_occupancy` 会保留。此时
即使 advisory lock 已释放，新实例也会在 Flyway、Run 恢复和业务开放前 fail-closed。

异常恢复必须由维护者先确认旧 Web 实例及其 transport 已停止，再使用精确旧实例 UUID
显式解除。以下命令不会删除 Run、Attempt、预算、历史或 Grant：

```powershell
docker compose exec postgres psql -U ragent -d ragent -Atc `
  "select instance_id from ragent_runtime.instance_occupancy where id = 1"

docker compose --profile verify run --rm --no-deps account-init `
  --spring.profiles.active=maintenance `
  --spring.main.web-application-type=none `
  --app.maintenance.command=release-instance `
  --app.maintenance.instance-id=<old-instance-uuid>
```

维护命令在旧 Web 实例仍持有 advisory lock、UUID 不匹配或占用不存在时拒绝执行。
它只解除精确实例占用，不证明远程 Provider 已停止收费，也不能恢复未知费用或自动重发。

产品 Live 授权同样使用维护进程，不需要启动 Live 或读取真实 API Key。以下示例只展示
合成参数，不代表创建有效真实费用授权，也不构成 F-13 Live 授权：

```powershell
docker compose --profile verify run --rm --no-deps account-init `
  --spring.profiles.active=maintenance `
  --spring.main.web-application-type=none `
  --app.maintenance.command=upsert-product-grant `
  --app.maintenance.grant-key=product-local `
  --app.maintenance.budget-scope=product-global `
  --app.maintenance.valid-from=2026-12-10T00:00:00Z `
  --app.maintenance.expires-at=2026-12-17T00:00:00Z `
  --app.maintenance.max-calls=20 `
  --app.maintenance.max-input-tokens=32768 `
  --app.maintenance.max-output-tokens=4096 `
  --app.maintenance.deadline-ms=120000 `
  --app.maintenance.max-cost-usd=1.00 `
  --app.maintenance.rag-allowed=true
```

全部 PRODUCT Grant 强制使用单一 `product-global` 预算域。新建、撤销、切换或续期
Grant 都共享累计调用、已结算费用、unknown 预留和全局异常状态；降低到已消费值以下
会拒绝，且同一时间只允许一个 ACTIVE PRODUCT Grant。对已有 ACTIVE Grant 再次执行
`upsert-product-grant` 会续期/调整上界但保留累计消费；显式追加额度使用
`append-product-grant-budget`、`--app.maintenance.additional-calls`、
`--app.maintenance.additional-cost-usd` 和非敏感 `--app.maintenance.evidence`。
`--app.maintenance.rag-allowed` 必须显式给出；旧 Grant 及未开启该位的授权只能用于
普通 Chat，不能用于 RAG Live。
使用 `product-grant-status`、`revoke-product-grant` 或 `freeze-product-grant` 进行
状态维护；撤销与冻结还需 `--app.maintenance.state-reason=<reason>`。ACTIVE 只能通过
`resume-product-grant` 和明确的 `--app.maintenance.evidence` 恢复；REVOKED 是终态，
不能恢复、追加预算或重新变为 ACTIVE/FROZEN，需要新建授权。

unknown 预留只能依据可靠证据显式处理。已知供应商用量时提供
`resolve-unknown-attempt`、`--app.maintenance.attempt-id=<uuid>`、
`--app.maintenance.input-tokens`、`--app.maintenance.output-tokens`、
可选 `--app.maintenance.cached-input-tokens` 和非敏感证据说明；证据确认未计费时可省略
Token，只记录证据释放预留。`unknown` 不会因重启、续期、删会话或删除账户自动清零。
收到但非法、不一致或超预留言的 Provider usage 会保留费用并以未解决异常冻结整个
PRODUCT 域。逐条以 `resolve-product-anomaly` 和证据完成审查后，仍需使用
`confirm-product-budget-review` 明确确认恢复备份或全局费用一致性，再显式 resume。

## PostgreSQL 备份与恢复

备份前先正常停止 App，确认没有新派发、RUNNING Run 或异常实例占用。脚本使用 PostgreSQL
17 标准 `pg_dump` custom format，默认写入被 Git 忽略的 `backups/`：

```powershell
docker compose stop app
pwsh -NoProfile -File scripts/postgres-maintenance.ps1 -Action Backup `
  -ComposeProject ragent-next -SourceDatabase ragent -ConfirmAppStopped
```
若确有已确认停止的遗留实例占用需要作为恢复证据保留，可通过直连合成 PostgreSQL 容器并
同时提供 `-PreserveStoppedOccupancy` 与精确 `-ExpectedOccupancyInstanceId <uuid>`；
脚本不会清除该记录。普通备份仍拒绝 RUNNING Run 和活动实例锁。

恢复验证只创建新的独立数据库，不覆盖本地体验库：

```powershell
pwsh -NoProfile -File scripts/postgres-maintenance.ps1 -Action RestoreVerify `
  -ComposeProject ragent-next -SourceDatabase ragent `
  -BackupPath .\backups\ragent-<timestamp>.dump `
  -ExpectedSha256 <sha256-from-backup-output> `
  -RestoreDatabase ragent_restore_<timestamp>
```

脚本用 `pg_restore --exit-on-error` 恢复，验证 Flyway 历史，冻结 PRODUCT Grant 和全局
预算门，将遗留 RUNNING 请求恢复为不自动派发的 FAILED，并保留 unknown 预留和已有实例占用。
若恢复库仍有占用标记，脚本输出 `webStartup=BLOCKED`；必须先确认对应旧实例和 transport
已停止，再按精确 UUID 显式解除。恢复后的普通 resume 或新授权不能绕过全局费用审查。
实际登录、双账户隔离、历史、费用、旧授权冻结和无自动重派发由
`PostgresBackupRestoreTests` 在独立合成库中验证；支持脚本本身的备份恢复也需在独立合成
Compose/PG 环境执行。非 Spring 测试的隔离库在测试类结束时回收，其余外部 PG 测试库在
测试 JVM 退出时回收；回收失败或 CI 发现残留会使测试门禁失败。备份文件和测试库不属于
发布制品。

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

依赖漏洞与许可检查由 CI 自动执行。Maven 使用固定版本的 Dependency Plugin 生成
test scope 实际解析坐标，并由 CycloneDX Maven Plugin 生成完整直接/传递依赖 SBOM；
固定 digest 的 OSV-Scanner 显式扫描该 SBOM 与 npm lockfile，不再依赖 Maven BOM
在线解析回退。`scripts/check-maven-dependency-scan.mjs` 会对实际 Maven 坐标、
CycloneDX components 与 OSV 实际抽取包做集合比较，同时核对 npm 覆盖和漏洞结果。
解析失败、非法或空结果、任一范围内依赖遗漏以及任何 OSV 漏洞均使 CI 失败。

`npm audit --audit-level=high` 继续检查当前 npm 漏洞。MojoHaus
`license-maven-plugin` 2.10.1 解析 Maven 传递依赖许可，随后
`scripts/check-licenses.mjs` 用同一许可允许列表检查 npm lockfile 和 Maven 清单；
缺失许可、未知许可或不在允许列表的结果均使 CI 失败。依赖清单或扫描门禁变化时
必须重新运行，不沿用旧候选结果。扫描器覆盖测试可用以下命令单独执行：

```powershell
node --test scripts/check-maven-dependency-scan.test.mjs
node scripts/check-maven-dependency-scan.mjs
```

停止应用：

```powershell
docker compose --profile verify down
```

## 本地 Stub 契约验证

Stub 是真实 HTTP 协议的本地确定性替身，不是第二个生产 Adapter。以下拓扑让应用经
WebClient 调用 internal 网络中的 Stub，并让浏览器和 API 经实际 Nginx 入口运行。
F-11 的 Stub 预算和 Attempt 持久化在 PostgreSQL；应用重启不会隐式返还历史消费或
未知预留。需要重复隔离试验时应重建仅含合成数据的独立测试数据库，不重置已有产品数据：

```powershell
docker compose -f compose.yaml -f compose.stub.yaml --profile verify --profile stub `
  up --detach --wait --force-recreate --build app proxy stub-chat canary-target
docker compose -f compose.yaml -f compose.stub.yaml --profile verify --profile stub `
  run --rm isolation-check
docker compose -f compose.yaml -f compose.stub.yaml --profile verify --profile stub `
  run --rm e2e-stub
docker compose -f compose.yaml -f compose.stub.yaml --profile verify --profile stub down
```

该场景验证 Nginx 主链路、首段早于完成、成功历史、已知 usage、Stop 后的真实
transport 退出，以及第 5 次调用在应用内被拒绝且 Stub 物理请求数不增加。
`compose.live.yaml` 提供显式 Live 配置边界和专用 Nginx stream gateway。App 只加入
internal 网络，并把固定 hostname `api.deepseek.com` 解析到 gateway；gateway 加入
独立 `provider-egress` 网络，仅按 SNI 将 `api.deepseek.com:443` TLS 透传到真实
Provider，其他 SNI 和端口失败。gateway 自身不带该 hostname alias，避免 DNS 自循环；
端到端 TLS 与证书校验仍由 App 完成。未证明出口、费率、预算和专项授权时不得启动。
产品授权保存在 PostgreSQL；Launch 只传入 `RAGENT_LIVE_GRANT_KEY` 指向目标授权，不再
读取 grant 文件。没有活动 PRODUCT grant、有效预算、精确资源匹配、受限出口或可读
secret 时，产品 Live 启动失败并保持关闭。

无凭据网络门禁可单独验证实际 allow/deny、DNS 自循环、直连绕过和连接计数：

```powershell
pwsh -NoProfile -File scripts/verify-live-egress.ps1
```

该脚本只启动 gateway、internal probe 和 canary，不启动 Live App，不读取
`RAGENT_NEXT_KEY`，不带 Authorization，也不发送模型 POST。TLS 连通性使用
`api.deepseek.com:443` 的无凭据 HEAD；gateway 日志只证明网络连接数，不能证明 HTTP
方法或 Provider POST 数。Live 的模型 POST 数必须由 App 在派发前维护的预算计数单独给出。
脚本会使用并删除空的临时 secret 占位路径，仅用于 Compose 插值；结束或失败均清理专用
Compose 项目和容器。

Live key 只允许由维护者从宿主机变量 `RAGENT_NEXT_KEY` 在专用运行中注入，不提供旧
变量 fallback。先用 `scripts/check-live-key-presence.ps1` 检查变量是否存在；该脚本
不读取或输出 Key。不要在其他预检中读取、打印或记录 Key 或其长度。将 Key 写入
Compose secret 的来源只能声明为 `environment: RAGENT_NEXT_KEY`，由 Compose 在运行时
向容器只读挂载为 `/run/secrets/ragent-next-key`。不能把 Key 写入仓库、`.env`、命令
参数、日志、CI 或截图；
正常产品重启可继续使用数据库中的有效 grant，但不会重置累计消费、未释放预留或异常
冻结。研发实验仍按每次精确授权独立执行，不得复用产品 grant。

## Local Chat API 与上限

- 认证：`POST /api/auth/login`（表单参数 `username`、`password` 与 CSRF header）建立
  HttpOnly Session；`GET /api/auth/me` 查询当前账户；`POST /api/auth/logout` 退出。
  账户禁用或口令重置后旧 Session 立即失效；登录失败保护有界。Live 在 F-10 候选中
  fail-closed 关闭。
- 私有会话：`POST /api/conversations` 新建；`GET /api/conversations` 列出当前账户
  会话；`GET /api/conversations/{id}/turns` 分页读取成功历史；
  `GET /api/conversations/{id}/runs/{runId}` 查询持久 Run 结果；
  `DELETE /api/conversations/{id}` 删除聊天正文与标题并保留必要无正文 Run 记录。
  跨账户私有资源统一视为不存在（404）。
- `GET /api/chat/nonce` 返回 Spring Security CSRF header、参数名和 token，以及只读
  `mode`、`syntheticDataOnly`、浏览器超时和固定 fixture；不返回 endpoint、模型或凭据。
- `POST /api/chat` 需要已认证 Session，接收
  `{"conversationId":"UUID","runId":"UUID","newConversation":false,"message":"..."}`，
  并通过 `text/event-stream` 返回。UI 先显式创建会话；`newConversation` 保留兼容
  语义，仍由服务端校验账户所有权。
- `POST /api/chat/cancel` 接收
  `{"conversationId":"UUID","runId":"UUID"}`，返回取消竞争后的实际终态。
- SSE 以 `started` 开始，随后为带连续序号的 `chunk`，最终为一个 `done`、
  `cancelled` 或 `error`。`done` 可包含 known/unknown 输入与输出 Token；Stop 使用
  独立请求，不先中止原流。
- 输入 trim 后最多 8,000 个 Unicode code point；请求体边界为 128 KiB，Spring 应用入口
  与 Nginx 均拒绝超限请求。
- 输出最多 16,000 个 Unicode code point，并以最多 32 code point 的非空块传输；
  客户端累计最多读取 256 KiB。服务端与客户端共同限制 chunk/事件数量、UTF-8 和 JSON
  转义后的体积。
- 服务端最多保存 32 个未删除会话（全局）、每会话 20 个成功 Turn 和 40 个 Run；
  成功 Turn 与 Run 终态持久化到 PostgreSQL，不因页面刷新、退出登录、服务重启或
  会话空闲自动删除。达到容量上限明确拒绝并提示维护，不静默淘汰历史。
  登录 Session 空闲 30 分钟失效，但持久聊天历史仍保留。Fake/Stub 最多 2 个全局
  worker；每会话 1 个执行槽且无等待队列。
- 页面刷新、新标签页或应用重启后重新登录可恢复成功历史；`New chat` 创建新的持久
  会话，不删除旧会话。停止或失败 Run 不提交 Turn；历史只包含完整成功 Turn。
- Fake/Stub 保持短 deadline/E2E 配置。产品候选统一为 Live deadline 120 秒、
  emitter 125 秒、浏览器 130 秒、Nginx 130 秒；单次输入 Token 32,768、输出 Token
  4,096。真实 Live 并发 1、单会话并发 1、零等待队列。
- F-12 产品授权使用持久 PRODUCT grant，并以唯一 `product-global` scope 串行化全局累计
  调用、费用、unknown 和异常门；研发 Stub grant 使用 `STUB_SYNTHETIC`，两者不能互借。
  真实调用只能经持久 Attempt/T2 预留进入既有 T3/T4，正常重启、切换或新建 Grant 保留
  累计消费，旧备份恢复会冻结 PRODUCT Grant 和全局预算门。
- `GET /api/chat/status` 展示模式、Provider/模型、授权状态、到期、估算已结算费用、
  未释放预留、可用估算和 unknown 数；供应商实际账单始终为 `UNCONFIRMED`，不冒充本地估算。
- `PATCH /api/conversations/{id}` 支持手动重命名。默认标题仍取首条成功用户消息的有界
  截取，不调用模型生成标题。
- 浏览器不自动重试；缺少 `done`、超时、空输出和协议错误均显示为不完整或失败。

## Knowledge 基础、摄取与检索（F-14/F-15 已合并）

登录后切换到 `Knowledge` 工作区，可创建账户私有知识库、上传 TXT/Markdown、查看文档状态
与原文、重命名和删除。文档原始字节、元数据与解码后的 UTF-8 文本保存在 PostgreSQL；文件名
只作元数据，不参与文件系统路径。原文在 UI 中以纯文本展示，不执行 HTML、不加载外部资源。

- `POST /api/knowledge-bases`、`GET /api/knowledge-bases`、
  `PATCH /api/knowledge-bases/{id}`、`DELETE /api/knowledge-bases/{id}`：知识库创建、
  列表、重命名和删除。
- `POST /api/knowledge-bases/{id}/documents?filename=manual.md`：原始 UTF-8 请求体上传；
  `Content-Type` 为 `text/plain` 或 `text/markdown`；提交后自动进入单槽摄取。
- `PUT /api/knowledge-bases/{id}/documents/{documentId}/content?filename=manual-v2.md`：
  创建新版本并摄取，失败时旧有效版本继续可用。
- `POST /api/knowledge-bases/{id}/documents/{documentId}/ingestion`：显式重试失败或未执行的
  最新版本；不自动重发已完成版本。
- `POST /api/knowledge-bases/{id}/search`：JSON `{"query":"...","limit":5}`，返回账户和
  知识库范围内当前有效版本的精确 cosine Top-K Chunk 与原文位置。
- `GET /api/knowledge-bases/{id}/documents`、
  `GET /api/knowledge-bases/{id}/documents/{documentId}`：文档列表、状态与版本元数据。
- `GET /api/knowledge-bases/{id}/documents/{documentId}/source`：以 `text/plain` 返回原文。
- `DELETE /api/knowledge-bases/{id}/documents/{documentId}`：删除文档、原文与版本。

单文件上限 64 KiB，单账户原文总量（含历史版本）上限 1 MiB；单账户最多 10 个知识库、
100 个文档，全局最多 1,000 个知识库、10,000 个文档、50,000 个版本和 256 MiB 原文。
空文件、非法 UTF-8、超限、非白名单格式、含路径分隔符或 ISO 控制字符的文件名均拒绝。
所有读取、上传、替换、重试、检索和删除均按服务端认证账户授权，跨账户访问统一返回不存在。
当前文档状态为
`UPLOADED`、`PROCESSING`、`READY` 或 `FAILED`；只有全部 Chunk/向量在同一短事务完成后，
Document 才切换 `activeVersionId` 并标记 `READY`。替换失败保留旧有效版本。分块目标
600、最大 800 code points、overlap 80；单文档最多 256 Chunk、单账户最多 2,000 Chunk。

默认 `APP_KNOWLEDGE_EMBEDDING_MODE=fake` 用于 Fake/CI 确定性验证。真实 CPU-only 本地
Embedding 使用内部 `ollama` 服务、固定模型 `qwen3-embedding:0.6b` 和 digest；模型不会由
应用自动下载。显式制备并启用：

```powershell
.\scripts\provision-ollama-embedding.ps1
$env:RAGENT_KNOWLEDGE_EMBEDDING_MODE = 'ollama'
docker compose up --build --detach --wait
```

Ollama 使用可选 `ollama` profile，只位于 internal `fake-only` 网络，不映射宿主端口；
模型由临时 `ollama-provision` egress 容器下载和校验，随后停止该容器，运行时无外网。
默认 Fake/CI 启动不会拉取或运行模型服务。真实外部生成 Live 仍默认关闭。

## Grounded RAG Chat（F-16 DONE）

在 Chat 工作区选择 `Knowledge Q&A` 并绑定一个账户私有知识库后，新建 RAG 会话。每轮问题
使用本地查询 Embedding、授权 Top-K 检索和 Evidence Gate；无有效证据时由程序返回
`INSUFFICIENT_EVIDENCE`，不创建生成 Attempt。有证据时服务端校验模型只能引用提供的
编号，并将同一编号写入 SSE `done.citations` 与历史引用。

- `POST /api/conversations` 接受显式
  `{"purpose":"RAG","knowledgeBaseId":"<id>"}`；普通 CHAT 不允许绑定知识库。
- `POST /api/chat` 对 RAG 会话传 `"purpose":"RAG"`；已有 RAG 会话从数据库恢复固定知识库。
- `GET /api/conversations/{id}/turns` 返回来源文件名、原文位置及
  `deleted`/`historicalVersion` 状态；删除来源不会改写历史回答或开放旧原文。
- Live RAG 还要求 PRODUCT Grant 显式 `ragAllowed=true`；旧 Grant 默认只能用于普通 Chat。

F-17 独立本地评估使用 pgvector、固定 CPU-only Ollama Embedding 和 Stub 生成，不启动
Live 路径。先在本机准备并复制合成评估模型，再运行：

```powershell
docker volume create ragent-f17-eval_ollama-data
docker run --rm --network none -v ragent-next_ollama-data:/from:ro `
  -v ragent-f17-eval_ollama-data:/to `
  busybox:1.37.0@sha256:a7dbc319b1438115a207e11930dc4bb3e643dcb3ec0bdd694bb36cd8fad289ec `
  sh -c "cp -a /from/. /to/"
docker compose -p ragent-f17-eval -f compose.yaml -f compose.stub.yaml `
  -f compose.f17-eval.yaml --profile ollama up --detach --wait `
  postgres ollama stub-chat
docker compose -p ragent-f17-eval -f compose.yaml -f compose.stub.yaml `
  -f compose.f17-eval.yaml build backend-test
docker compose -p ragent-f17-eval -f compose.yaml -f compose.stub.yaml `
  -f compose.f17-eval.yaml --profile ollama run --rm --no-deps backend-test `
  ./mvnw --offline --batch-mode --no-transfer-progress `
  -Dtest=LocalRagEvaluationTests test
```

完整 F-17 本地定向门禁同时覆盖 RAG API、Gate、取消、deadline 与 Ollama 不确定结果：

```powershell
$f17Tests = 'LocalRagEvaluationTests,KnowledgeRagRetrieverTests,' +
  'GroundedRagIntegrationTests,ChatControllerTests,ChatCancelTests,' +
  'ChatDeadlineTests,OllamaKnowledgeEmbeddingClientTests,' +
  'KnowledgeInferenceUncertainTests'
docker compose -p ragent-f17-eval -f compose.yaml -f compose.stub.yaml `
  -f compose.f17-eval.yaml --profile ollama run --rm --no-deps backend-test `
  ./mvnw --offline --batch-mode --no-transfer-progress `
  "-Dtest=$f17Tests" test
```

清理：

```powershell
docker compose -p ragent-f17-eval -f compose.yaml -f compose.stub.yaml `
  -f compose.f17-eval.yaml down
```

固定 40 问集不得在评测后修改；本轮已用于缺陷诊断，因此其复跑结果是阶段回放，不是
Gate 冻结后的未观察最终 holdout。当前候选实测、RAG-11 人工决定、RAG-01–12
候选矩阵及 Release 边界见
[F-17 EVIDENCE](docs/F-17-EVIDENCE.md)。

## 测试命令

后端构建（PowerShell，不执行需要隔离网络的 JUnit）：

```powershell
cd backend
.\mvnw.cmd --batch-mode --no-transfer-progress -DskipTests package
```

后端测试使用真实 PostgreSQL。实际验收路径是 CI Build & Test 的 job-level
`postgres:17` service，以及 Compose `backend-test` 的 Compose PostgreSQL 服务。
F-12 标准化 `PostgresBackupRestoreTests` 还要求同主版本 `pg_dump/pg_restore` 17；
CI 与 `Dockerfile.backend-test` 从 PostgreSQL 官方 apt 仓库安装客户端。Testcontainers
自动启动路径在本轮当前宿主未运行，保持 `NOT_RUN`，不替代 Compose/外部 PostgreSQL 证据。
也可显式指向外部测试库：

```powershell
$env:RAGENT_TEST_DB_URL = 'jdbc:postgresql://127.0.0.1:5432/ragent_test'
$env:RAGENT_TEST_DB_USER = 'ragent'
$env:RAGENT_TEST_DB_PASSWORD = 'ragent'
cd backend
.\mvnw.cmd --batch-mode --no-transfer-progress test
```

Compose 内执行完整适用后端门禁：

```powershell
docker compose --profile verify build backend-test
docker compose --profile verify run --rm backend-test
```

已合并 V1/V2/V3 保持不变；F-12 依次使用 V4、V5 前向 migration。V4 增加 Conversation
模式、产品授权/费率/预算 scope 和 unknown 处置元数据；V5 增加 `revoked_at`、一致性与
不可更新约束，将 REVOKED Grant 固化为终态。实例占用本身位于独立 bootstrap schema
`ragent_runtime`，先于 Flyway/恢复建立且不写入业务 migration 历史。已有旧测试库应
使用仅含合成数据的独立库验证升级，不要关闭 Flyway 校验或跳过 migration 验证，也不得
删除正式迁移历史。

前端依赖、检查与构建：

```powershell
cd frontend
npm ci
npm run lint
npm test
npm run build
```

Local Chat 版本验收使用 Compose `e2e` 服务执行 Playwright，页面和 API 都经过实际 Nginx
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

## v0.0.2 可运行发布包方案

发布包由同一已验 app 镜像、固定 digest 的 Nginx 镜像、`compose.yaml`、
`proxy/nginx.conf`、SOURCE 元数据、README/LICENSE 和逐文件 SHA-256 清单组成；
不包含源码构建或发布服务。必须从干净 checkout 生成，镜像标签不能替代源码和制品
身份。候选阶段可按以下标准 Docker 命令生成并实际运行验证：

```powershell
$version = '0.0.2'
$release = Join-Path $PWD "release/ragent-next-$version"
if (Test-Path -LiteralPath $release) { throw "Release directory already exists: $release" }
$sourceSha = (git rev-parse HEAD).Trim()
$sourceTree = (git rev-parse 'HEAD^{tree}').Trim()
if ((git status --porcelain)) { throw 'Build releases from a clean checkout' }
$nginxTag = 'nginxinc/nginx-unprivileged:stable-alpine'
$nginxDigest = "$nginxTag@sha256:f5116ed4606f3eb015dd4a8e28cb9b351476dc0ad4bc6e9f93b19cec130cdf03"
$env:RAGENT_VERSION = $version
docker compose build app
docker pull $nginxDigest
docker tag $nginxDigest $nginxTag
if ((docker image inspect --format '{{.Id}}' $nginxTag).Trim() -ne
    'sha256:f5116ed4606f3eb015dd4a8e28cb9b351476dc0ad4bc6e9f93b19cec130cdf03') {
  throw 'Nginx tag does not match the approved digest'
}
New-Item -ItemType Directory -Path $release | Out-Null
docker image save --output (Join-Path $release 'images.tar') `
  "ragent-next:$version" `
  $nginxTag
Copy-Item compose.yaml, README.md, LICENSE -Destination $release
New-Item -ItemType Directory -Path (Join-Path $release 'proxy') | Out-Null
Copy-Item proxy/nginx.conf -Destination (Join-Path $release 'proxy')
$appImageId = (docker image inspect --format '{{.Id}}' "ragent-next:$version").Trim()
@(
  "version=$version"
  "source-commit=$sourceSha"
  "source-tree=$sourceTree"
  "app-image=ragent-next:$version"
  "app-image-id=$appImageId"
  "nginx-image=$nginxDigest"
  "nginx-image-id=sha256:f5116ed4606f3eb015dd4a8e28cb9b351476dc0ad4bc6e9f93b19cec130cdf03"
) | Set-Content -Encoding ascii (Join-Path $release 'SOURCE.txt')
$hashLines = foreach ($file in
    Get-ChildItem -LiteralPath $release -File -Recurse |
      Where-Object Name -ne 'SHA256SUMS' | Sort-Object FullName) {
  $relative = [IO.Path]::GetRelativePath($release, $file.FullName).Replace('\', '/')
  $hash = (Get-FileHash -LiteralPath $file.FullName -Algorithm SHA256).Hash.ToLowerInvariant()
  "$hash  $relative"
}
$hashLines | Set-Content -Encoding ascii (Join-Path $release 'SHA256SUMS')
```

在发布包目录校验全部文件，然后移除本地源镜像引用、仅从归档加载并启动：

```powershell
Set-Location release/ragent-next-0.0.2
$version = '0.0.2'
$nginxTag = 'nginxinc/nginx-unprivileged:stable-alpine'
foreach ($line in Get-Content SHA256SUMS) {
  if ($line -notmatch '^([0-9a-f]{64})  (.+)$') { throw "Invalid checksum line: $line" }
  $expected = $Matches[1]
  $relative = $Matches[2]
  $actual = (Get-FileHash -LiteralPath $relative -Algorithm SHA256).Hash.ToLowerInvariant()
  if ($actual -ne $expected) { throw "Hash mismatch: $relative" }
}
$source = Get-Content SOURCE.txt | ConvertFrom-StringData
docker image rm "ragent-next:$version" $nginxTag
docker load --input images.tar
if ((docker image inspect --format '{{.Id}}' $source.'app-image').Trim() -ne
    $source.'app-image-id') { throw 'Loaded app image identity mismatch' }
if ((docker image inspect --format '{{.Id}}' $nginxTag).Trim() -ne
    $source.'nginx-image-id') { throw 'Loaded Nginx image identity mismatch' }
$env:RAGENT_VERSION = $version
docker compose up --pull never --no-build --detach --wait
docker compose down
```

启动后打开 `http://127.0.0.1:8080`，验证首发增量、完成、取消、取消后继续和停止
清理。`SHA256SUMS` 包含包内除自身以外的每个文件；`SOURCE.txt` 绑定源码
commit/tree、app image ID 和 Nginx image ID。Tag/Release 必须由维护者另行批准；
发布时应上传同一已验制品及其完整哈希清单，不用重新构建的不透明副本替代。

## 当前边界

- v0.0.2 已提供发布的 Fake-only 临时多轮、成功历史、New Chat、幂等、内存 TTL、
  Stop/Stopping、Cancel API、唯一终态竞争和有界 worker 回收。
- v0.1.0 的 WebClient + Reactor Netty 技术路径已由 F-07 合并；F-08 增加受控
  Fake/Stub/Live 模式；默认仍只运行 Fake。受控 Live、Tag 和 Release 已按独立授权完成，
  部署未获授权。
- F-10 已合并，提供本地账户认证、账户隔离、PostgreSQL 持久会话/历史、刷新与重启
  恢复；本地运行须先创建账户。
- F-11 已合并，提供每 Run 唯一持久 Attempt、派发前事务预留、known/unknown 费用状态、
  幂等结算、PostgreSQL advisory lock + 持久实例占用及不重发的启动恢复。
- F-12 已合并 DONE（PR #31 → main `311e00b85c3c5a26ffcf7c12dcea2efee15698ec`），
  增加持久 PRODUCT 授权和费率快照、单一真实 T2-T4 路径、模式隔离上下文、
  8000/16000 字符与 32768/4096 Token 等资源上界、安全 Markdown、复制、重命名、
  V4/V5 迁移和实际异库备份恢复。真实 Live 出站仍关闭。
- F-13 专项 Live 验收已完成（2026-12-12，72 小时授权）；正常完成、多轮上下文、
  Stop、usage/费用、历史与容量证据已归档，Key 已删除、Live 已关闭。
- v0.0.1、v0.0.2、v0.1.0、v0.2.0 Tag/Release 已完成，均未部署。发布不等于部署，
  也不构成生产运行或 SLA 承诺。
- v0.2.0 Reliable Chat 已正式发布（F-01–F-13 DONE、REL-01–12 PASS、发布后 CI
  `48923769004` 5/5 PASS）；Tag/Release `v0.2.0` 指向 main
  `dd85adbd0adddb3f307f1bf4dc9dc3a60611f4f3`，未部署。
- v0.3.0 Basic RAG 第六轮设计 Rev.1 已批准：F-14/F-15 已实际准入并合并，F-16
  已完成并合并，F-17D 候选 RAG-01–12 已闭合（Issue #41）；Release 仍待 PR、CI
  和维护者审批。
  合同见
  [RAG](docs/design/RAG.md)。

| 文档 | 权威职责 |
| --- | --- |
| [PRODUCT](docs/PRODUCT.md) | 产品目标、边界与研究方向 |
| [ROADMAP](docs/ROADMAP.md) | 版本交付、技术引入时机和验收 |
| [ARCHITECTURE](docs/ARCHITECTURE.md) | 架构、技术取舍与已批准演进合同 |
| [CHAT](docs/design/CHAT.md) | Chat 行为、安全与验收（v0.1.0 已发布；v0.2.0 已发布，REL-01–12 PASS） |
| [RAG](docs/design/RAG.md) | v0.3.0 Basic RAG 合同、验收与准入（F-14–F-16 DONE；F-17 CANDIDATE READY） |
| [F-07 ADMISSION](docs/F-07-ADMISSION.md) | 框架选型决定、依赖和回归证据 |
| [F-09 RELEASE](docs/F-09-RELEASE.md) | v0.1.0 发布身份、Live 验收和账单限制 |
| [F-14 ADMISSION](docs/F-14-ADMISSION.md) | pgvector 镜像身份、V5→V6 迁移与备份恢复准入证据 |
| [F-15 ADMISSION](docs/F-15-ADMISSION.md) | Ollama 固定 Embedding、V7 摄取检索与备份恢复准入证据 |
| [F-17 EVIDENCE](docs/F-17-EVIDENCE.md) | F-17D 候选验收、固定 Eval、人工决定与 RAG-01–12 矩阵 |
| [DEVELOPMENT](docs/DEVELOPMENT.md) | 协作、授权、Git、测试及交付规则 |
| [AGENTS](AGENTS.md) | Codex 常驻规则及文档导航 |
