# F-07 Framework Admission Decision

状态：`MERGED / DONE`

原准入基线：`032185029db34f84262c47d987a5066f68bc80dd`（main）

合并结果：main `c6e405407420a0cc68768c26272f5da6d3d18945`

本文是框架准入的决策证据，不是新的产品合同或操作授权。行为、安全和验收仍以
[CHAT](design/CHAT.md)、[ROADMAP](ROADMAP.md) 和 [ARCHITECTURE](ARCHITECTURE.md) 为准。

## 决定

淘汰 Spring AI 2.1.0，确定 Spring WebClient + 显式 Reactor Netty 为唯一生产技术路径。
生产依赖只增加 `spring-webflux:7.1.0` 与 `reactor-netty-http:1.4.0`；其闭包包含
`reactor-core:3.9.0` 和 `reactive-streams:1.0.4`。维护者已批准上述最小依赖及
`reactive-streams` 的 `MIT-0` 许可证，完整依赖、许可和漏洞门禁仍按后端 POM 执行。

## 淘汰与修正后的归因

- **决定性阻断**：Spring AI 2.1.0 的公开流完成信号不能区分合法 `[DONE]` 与缺失
  `[DONE]` 的 EOF。候选会把缺少明确协议终止的流当作正常完成，违反成功终态合同。
- **可配置问题**：默认跟随 302 是传输配置问题，不是框架不可修正的根因。选中实现
  显式设置 `followRedirect(false)`，并以物理请求数验证只请求一次。
- **候选实现不满足合同**：Spring AI 候选默认接受超过 32 KiB 的 SSE 帧。选中实现
  自行维护有界读取状态，并分别限制单帧 32 KiB、解压后累计 256 KiB、事件 1024 个。
- Spring AI 的 `maxRetries=0` 路径和取消退出曾通过观察；无需重做落选实验。其生产
  依赖、对照代码和临时实验 CI 已移除。

## 生产接入

- 保留 Spring MVC、现有 `ChatStore`、Run 状态、Conversation、SSE 和资源容量模型，
  未引入通用 Provider SPI。
- 包内最小模型边界由 `ChatModelClient/ChatModelCall` 表达；Fake 与 WebClient 共用
  `ChatService`、执行任务、历史快照、成功 Turn 原子提交、取消和终态路径。
- `WebClientChatModelClient` 固定 system/history/current user 顺序，不使用重试或
  redirect，不启用自动工具调用。
- 总 deadline 使用 `System.nanoTime()`，不会因后续帧或 keepalive 重置。
- worker 在完成或取消后关闭底层调用并等待 Reactor Netty transport 实际退出，然后才
  返回；现有 `ChatExecutionTask` 因而只在物理退出后释放执行容量。
- SSE 解析拒绝非法 JSON、错误 choice 数、tool calls、非 stop finish、缺失 `[DONE]`、
  DONE 后数据、空输出和超限读取。usage 可 known 或 unknown。
- V1 已区分明确 4xx 拒绝与 5xx/连接/超时 UNKNOWN；V2 的 Cancel 访问会立即淘汰过期
  会话；V3 在准入时预留成功 Turn 槽；V4 的分段、终态和送达分离由共享路径测试覆盖。
  V5 通过现有异常/取消生命周期回归验证，未进行无证据重构。

生产 Adapter 由显式模式装配；默认应用仍装配 Fake。F-08 负责的显式模式、UI、网络安全
拓扑、secret 与 Live 预算已实现并合并；真实 Live 仍须 F-09 专项授权，本记录不宣称
真实 Live 已验证。

## 正式回归证据

- `WebClientChatModelClientTests`：14 项，覆盖请求角色顺序、明确终止、429/502 分类、
  redirect 单请求、取消 socket EOF、帧/累计/事件边界和不可重置总 deadline。
- `WebClientChatServiceTests`：4 项，覆盖真实 transport 经共享 Chat 生命周期、history、
  usage、provider error 映射和上游小片段到下游 32 code point 分段。
- `ChatServicePhysicalExitTests`：证明 done 已送达后，若 transport 尚未退出，容量仍被
  占用且后续请求得到 429；实际退出后容量才恢复。
- `ChatServiceDeadlineRaceTests`：即使合法 Completed 在总 deadline 之后才返回，也不得
  提交成功 Turn，终态必须为 `deadline_exceeded`。
- 前端协议边界同步到最多 64 个 chunk/66 个业务事件；完整前端 22 项单测、lint、
  typecheck 和生产构建通过。
- 原有 FIRST/LOCAL、安全、取消、并发、窗口边界和 Fake 回归继续执行；本地完整后端
  套件为 75 项，73 PASS、2 项仅因未设置隔离 canary 而 SKIP。
- 固定 JDK 容器 `--network none` 执行同一完整套件：75 项，73 PASS、2 项 canary 条件
  测试 SKIP；所有 loopback Stub 与 WebClient transport 测试通过。
- 最终生产闭包：116 个 Maven 坐标、116 个 CycloneDX 组件、OSV 覆盖 116 个坐标且
  漏洞 0；第三方许可报告 112 个条目通过现有允许列表。
- 真实模型、真实凭据及 Live：NOT_RUN。本记录不包含 F-08 验收、Tag/Release 或部署。

## 剩余风险

- 当前只验证本地确定性 HTTP Stub；F-09 已固定 DeepSeek endpoint、`deepseek-flash`
  和 thinking disabled，真实认证、TLS、网络出口、费率和 Live grant 仍须单独批准。
- `ChatModelCall` 的有界事件队列只服务于现有 Chat 生命周期，不是通用流平台；后续
  若需要重放、恢复或多 Provider，另行设计，不扩展本机制。
- 默认 Fake-only 行为不得因本次接入而放宽；F-08 的模式切换已按其精确候选完成审查与合并。
