# F-07 Framework Admission Experiment

状态：`EXPERIMENT_COMPLETE / SELECTION_PENDING`

基线：`032185029db34f84262c47d987a5066f68bc80dd`（main）

日期：2026-12-09

本目录只保存框架准入的隔离试验、确定性证据和依赖审查结果，不是生产依赖批准，
也不是永久第二套产品合同。实验不会调用真实模型、读取真实凭据或修改 F-08。

## 方法

- 候选 A：Spring AI `2.1.0` 低层 `OpenAiChatModel`，其实际网络层为 OpenAI Java
  SDK `4.101.0` + OkHttp `4.12.0`。
- 候选 B：Spring WebClient + 显式 Reactor Netty 出站配置，加一个只保留当前 Chat
  所需的有界 SSE 解析器。
- 两者使用同一个 JDK `HttpServer`/raw socket 确定性 Stub，验证实际 HTTP POST、完整
  system/user 顺序、物理请求数、明确 `[DONE]`、429、302、取消（以及推荐候选超时）后的
  socket 退出，以及单帧、累计字节和终态规则。
- 隔离测试使用固定 JDK 镜像、`--network none`、离线 Maven 仓库；canary 负例与本地
  loopback Stub 同时执行。CI 不接触真实模型或秘密。

## 结果

| 检查 | Spring AI 2.1.0 | WebClient + Reactor Netty |
|---|---|---|
| 依赖与公开 API 可编译 | PASS | PASS |
| 正常文本、stop、usage 与请求角色顺序 | PASS | PASS |
| 429 且 `maxRetries=0` 时只有一次物理请求 | PASS | PASS |
| Cancel dispose 后实际 socket 退出 | PASS | PASS |
| 总 deadline 后实际 socket 退出 | NOT_RUN：候选已被三项合同阻断，不再扩展夹具 | PASS |
| 缺失 `[DONE]` 的 EOF 不得成功 | **FAIL：EOF 被当作正常完成** | PASS：协议错误 |
| 302 不得产生第二次请求 | **FAIL：跟随到第二个请求** | PASS：只请求一次 |
| 64 KiB 单帧必须在 32 KiB 边界拒绝 | **FAIL：默认接受 64 KiB** | PASS |
| 累计超过 256 KiB 必须拒绝 | 无公开默认边界 | PASS |
| `length` 即使带 `[DONE]` 也不得成功 | 未作为本阶段胜出前提 | PASS |

结论：Spring AI 2.1.0 能建立基本流和可取消 transport，但其默认行为隐藏 EOF/`[DONE]`
差异、跟随重定向并接受大于合同上限的帧，因此按已批准准入规则淘汰。WebClient +
Reactor Netty 候选通过本阶段定向合同，推荐作为 F-07 继续实现的基础。

推荐不等于生产依赖或 Adapter 已批准。后续只能保留一个生产 Adapter，Spring AI/OpenAI
SDK/OkHttp 路径及本目录中的对照依赖不得进入生产闭包。

## 依赖审查

- 实验 classpath：128 个 Maven 坐标；CycloneDX `1.6` SBOM 128 个组件；OSV 实际
  覆盖 128 个坐标，发现漏洞 0。
- 第三方许可报告：124 个条目（同版本的多平台 classifier 合并）。除以下待批准项外，
  当前发现均命中现有允许列表：
  - `org.reactivestreams:reactive-streams:1.0.4`：`MIT-0`
  - `org.antlr:ST4:4.3.4`：报告名为 `The BSD License`
  - `org.antlr:antlr-runtime:3.5.3`：报告名为 `BSD licence`
- `reactive-streams` 属于 WebClient/Reactor 运行时闭包，因此其 `MIT-0` 文本需在增加
  生产依赖前由维护者批准或更新允许列表。ANTLR 两项来自被淘汰的 Spring AI 路径。
- Spring AI 路径额外引入 OpenAI Java SDK、OkHttp/Kotlin、两套 Jackson major、
  ANTLR/ST4、JSON Schema/Swagger、JTokkit 和 Micrometer 等较多传递依赖。

实验结果文件位于 Maven 的 `target/`，不提交重复证据副本：

- `target/dependencies.txt`
- `target/sbom/bom.json`
- `target/sbom/osv-results.json`
- `target/licenses/THIRD-PARTY.txt`

`check-evidence.mjs` 检查 Maven 坐标、SBOM、OSV 的实际集合完全一致、无漏洞，并报告
待许可审批项。它防止空扫描、遗漏依赖和把未知许可静默当作通过。

## 复现

```powershell
cd experiments/framework-admission
..\..\backend\mvnw.cmd --offline --batch-mode --no-transfer-progress test
node check-evidence.mjs
```

隔离执行由 CI 的 `Run framework admission tests without network` 步骤完成；容器使用
`--network none`，canary 地址不可达，本地 loopback Stub 仍可运行。

| 验证 | 结果 |
|---|---|
| 主机候选测试 | 16 项：15 PASS，1 SKIPPED（canary 只在隔离容器启用） |
| `--network none` 隔离候选测试 | 16 PASS |
| 坐标/SBOM/OSV 集合一致性 | 128 / 128 / 128 PASS |
| OSV 漏洞 | 0 |

## 风险与待决事项

- 推荐仍有未关闭的 `MIT-0` 生产许可审批，不得在批准前修改生产 POM。
- WebClient 候选的手写部分仅是有界 SSE 帧/协议解析，不是通用响应式框架；进入生产前
  仍需按 MIN-03/04/05/06 扩展 usage-only、半流、非法帧、物理计数和资源回收证据。
- 本次没有真实 Provider、endpoint、model 或费用证据；MIN-01–12 不得因此自动 PASS。
- 隔离容器启动和库类加载较慢，测试使用 30 秒 JUnit 硬上限、5 秒 HTTP timeout 和
  raw socket EOF 作为实际退出证据；这些是试验边界，不是产品时延。
- 尚未开始 F-08，未新增生产 Adapter，未调用真实模型。

需要维护者决定：

1. 是否批准 WebClient + Reactor Netty 作为唯一继续候选，并淘汰 Spring AI 路径。
2. 是否批准 WebClient 生产依赖及 `reactive-streams` 的 `MIT-0` 许可。
3. 是否授权后续 F-07 实现阶段将选中 transport 接入现有 Chat 生命周期。
