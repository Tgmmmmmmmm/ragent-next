# Chat — 行为合同与验收基线（v0.2.0 已发布 / REL-01–12 PASS）

v0.0.1 First Chat、v0.0.2 Local Chat 和 v0.1.0 Minimal Chat 已发布，其合同分别由
FIRST-01–07 和 LOCAL-01–12 保留并继续用于适用回归。v0.0.2 的 F-04/F-05/F-06 已完成，
Tag/Release 已发布，尚未部署。
v0.1.0 Minimal Chat 的 A–H 设计已经维护者批准；F-07 已确定 WebClient + Reactor Netty，
接入现有 Chat 生命周期并从 main `c6e405407420a0cc68768c26272f5da6d3d18945` 合并。
F-08 已实现受控模式，并从 main `9e087f2684295532ba25dd42560df4c5126798ee` 合并、
DONE。v0.1.0 发布源码为 `06e00c2e7e1a95000f4495728e48ec1794f240a0`，Tag/Release 为
`v0.1.0`。实际受控 Live、输出中 Stop、容量回收和平台记录已确认；MIN-11/MIN-12 关闭，
供应商账单金额保持 `UNCONFIRMED`。任务和验收事实以实际 Issue/PR、Git、CI 和发布制品为准。

v0.2.0 Reliable Chat 第五轮最终设计审批稿 Rev.1 已获维护者批准
（`ROUND_5_DESIGN_APPROVED`）：接受产品范围、D1–D11、F-10–F-13、REL-01–12 及参数验证
机制。F-10 已通过 PR #27 合并，F-11 已通过 PR #29 合并，提供认证、持久聊天、持久
Attempt/预算、可靠事务、单实例和恢复。F-12 已通过 PR #31 合并到 main
`311e00b85c3c5a26ffcf7c12dcea2efee15698ec`，DONE，Issue #30 已关闭；V5 撤销终态迁移
已随合并进入 main。F-13 专项 Live 验收已完成并通过独立复审；REL-01–11 非 Live PASS，
REL-12 Live 场景 PASS；PR #33 已合并到 main
`dd85adbd0adddb3f307f1bf4dc9dc3a60611f4f3`，发布后 CI `48923769004` 5/5 PASS，
v0.2.0 已正式发布（未部署）。专项 Live Grant 已撤销、Key 已删除、默认模式恢复为 Fake，
供应商实际账单保持 `UNCONFIRMED`。

## v0.0.1 First Chat（RELEASED）

用户打开同源本地页面，输入合成问题，发送后看到确定性 Fake 模型分批响应，最后显示
完整文本或明确失败。单次请求即可；使用 POST + fetch 读取 SSE，不建立独立 Run REST、
通用事件总线或 Publisher。

| ID | 可执行验收 |
|---|---|
| FIRST-01 | 输入非空且有长度限制，实际后端 Fake 返回分批文本；UI 顺序正确，完成时内容完整，按文本安全渲染（不直接渲染不可信 HTML）。 |
| FIRST-02 | 前端单测用测试可控 gate 证明生成尚未完成时首段可见；真实浏览器 E2E 经实际 Nginx 入口记录首段出现时仍为 `Streaming`、随后才 `Complete`，不以固定 sleep 猜测时序。 |
| FIRST-03 | 明确完成与错误；异常/截断/超时/空输出不能显示为成功；部分文本可保留并标记不完整。不自动重试。 |
| FIRST-04 | 输入、输出、并发、缓冲和执行时间均有明确上限；浏览器断开等异常有界清理，不承诺远端取消。独立 Stop 按钮及完整取消竞争在 v0.0.2 F-05。 |
| FIRST-05 | 从首个 demo 起仅宿主 loopback 可达、校验 Host/Origin（可信代理、端口以实际拓扑为准）、请求 nonce 防跨站调用，不开放任意 CORS；对错误来源/缺失 nonce 有动态负例。nonce 是请求防护，不是用户认证；只准合成数据、无私有文档和对外服务。 |
| FIRST-06 | Fake-only，无真实 SDK、凭据读取及任意 endpoint；默认拒绝未知模式与配置污染；应用、后端测试及 Playwright 进程/浏览器无外部模型网络出口，纯前端单测可普通执行但不得访问外部模型；使用可控 canary 验证拒绝和允许的本地流正常。不得尝试真实模型域名/密钥。 |
| FIRST-07 | 一条真实浏览器 E2E 覆盖发送、首段与完成；必要负例及后端/前端测试；干净构建、实际制品运行和停止。 |

v0.0.2 的 F-06 必须回归仍适用的 FIRST 合同；v0.0.1 的既有结果不作为新 SHA 的
自动 PASS。旧版一问一答 API 客户端兼容不在 v0.0.2 承诺内。

## v0.0.2 Local Chat（RELEASED）

### 已批准范围

- 仅 Fake-only 临时 Local Chat；不引入真实模型、持久化、Provider SPI、Agent、RAG、
  MCP、分布式任务、自动重试、重放或断线恢复。
- 服务端内存保存成功历史；页面刷新、新标签页和 New Chat 创建新会话。生成期间禁用
  New Chat；服务重启丢失全部状态。不使用 localStorage/IndexedDB 持久化聊天。
- 最小 Run 四状态；唯一终态；只有成功时原子提交完整用户/助手消息对。
- 保留 POST SSE，F-05 新增独立 POST Cancel；浏览器生成 UUID；终态竞争先完成合法
  原子转换者胜出。
- Run ID 是会话内幂等键；有效会话内不重复准入，不自动重试、不重放。
- 默认零新增运行时依赖，保留现有 Java 21、Spring Boot/MVC/SseEmitter、固定线程池、
  React/TypeScript/fetch/AbortController、JUnit/Vitest/Playwright 和
  Compose/Nginx/Spring Security 技术栈；暂不新增覆盖率门禁。
- 顺序执行 F-04 → F-05 → F-06，分别独立审查与审批；Tag/Release 单独授权。

### 业务模型与原子性

内存模型为：

- Conversation：ID、活动时间、成功历史、当前 Run、幂等记录。
- Turn：完整 user/assistant 文本对。
- Run：ID、归属、规范化请求、状态、起止时间、输出或失败原因。
- Event：Run ID、连续序号和该 Run 的业务数据。

不引入 Attempt 或 Event Store。Run 只有 RUNNING 以及 SUCCEEDED、CANCELLED、FAILED
中唯一一个终态，终态不可逆。RUNNING 只能进入一个终态。

SUCCEEDED 与完整 Turn 的追加必须在同一原子业务操作中完成且恰好一次。失败、取消、
deadline、断开及其他非成功终态不得提交部分 Turn，包括用户输入；准入前拒绝不创建
已接收 Run。业务终态、事件送达和物理 worker 退出是三个不同事实。

完成、取消、异常、deadline 和断开竞争由首个合法原子终态转换决定；已提交成功不得
撤销。终态后拒绝迟到业务输出；每条流最多发出一个终态事件，断线可能导致该事件无法
送达。重复 Cancel 返回已有终态。

Future 注册与取消必须握手，不丢早到取消。只有实际执行退出，或确定从未启动，才能
归还全局及会话执行槽；业务终态后尚未退出的 worker 仍占用容量。不得把
`Future.cancel` 的返回值当作退出证明。SSE 网络发送、等待 Future 和 sleep 不持有业务
锁；正常事件经过单一发送路径，避免多个回调发送矛盾终态。协作式中断和 deadline 必须
真正阻止后续生成并约束资源生命周期。

Fake 必须实际消费准入时的成功历史快照，并用确定性响应证明：第一轮成功→第二轮可
观察第一轮→第三轮取消或失败→第四轮只观察此前成功的轮次。无需模拟自然语言智能。

### API、幂等与终态

保留 GET `/api/chat/nonce`。POST `/api/chat` 接收并流式执行；F-05 新增
POST `/api/chat/cancel`。两个 POST 使用同等 Host、Origin、CSRF 和同源保护。

Chat 请求：

```json
{"conversationId":"UUID","runId":"UUID","newConversation":true,"message":"Synthetic question"}
```

ID 必须是合法 UUID，`newConversation` 必须是布尔值。消息沿用首版语义：先执行
`strip`，空消息拒绝，再按 Unicode code point 计数且不得超过 500。幂等绑定使用该
strip 后文本以及 `newConversation` 语义。

- 新 ID + `true`：首次准入时创建会话。
- 已存在 ID + `false`：继续已有会话。
- 不存在或已过期 ID + `false`：404。
- 已存在 ID + `true` 且为原请求重复：按幂等处理。
- 已存在 ID + `true` 但为不同 Run：409 `idempotency_conflict`；无永久墓碑。

幂等作用域为 `(conversationId, runId)`。同键且规范化输入和请求语义相同：

- Run 仍 RUNNING：409 `duplicate_run`。
- Run 已终态：409 `duplicate_run`，不重放、不重新执行、不返回重复输出。

同键但内容或 `newConversation` 语义不同：409 `idempotency_conflict`。不同 Run ID
使用相同文本允许新一轮。重复 Chat 的 409 使用 ProblemDetail，响应包含稳定字段
`code`、`runId`、`runStatus`；运行中 `runStatus` 为 RUNNING，终态时为实际终态。

准入前拒绝不消费 Run 配额。有效会话内不提前删除幂等记录；过期或重启后不保证去重。
前端不自动重试未知结果。仅保证当前进程有效会话内至多一次执行准入，不宣称分布式
exactly-once。

F-05 的 Cancel 请求为：

```json
{"conversationId":"UUID","runId":"UUID"}
```

匹配会话和 Run 归属后返回 HTTP 200 JSON：

```json
{"conversationId":"UUID","runId":"UUID","status":"CANCELLED"}
```

`status` 是取消竞争后的实际终态，因此也可能为 SUCCEEDED 或 FAILED。目标未知或会话/
Run 已过期返回 404，不创建墓碑。Stop 到达早于准入时不得假称已取消。尚未发送的请求
可本地取消；已发送但准入未确认时可尝试 Cancel，若得到未知结果则 abort 并提示；
正常 Stop 使用独立请求，不先 abort 原流。正常 Fake 环境取消及 worker 回收目标为
1 秒内，不保证任意网络条件。

### SSE 协议

每个已接收 Run 的流绑定该 Run。事件必要字段为：

| event | data |
|---|---|
| started | `runId`, `sequence` |
| chunk | `runId`, `sequence`, `text` |
| done | `runId`, `sequence`, `chunks` |
| cancelled | `runId`, `sequence` |
| error | `runId`, `sequence`, `code` |

正常 SSE 的 `started` 必须是首业务事件，sequence 从 1 连续递增。chunk 非空，done
必须有有效输出，`chunks` 必须等于实际 chunk 事件数。客户端校验 runId、JSON、顺序、
事件类型、输出上限和终态；未收到合法终态即 EOF 不得显示成功。不保留 Event List，
不支持 Last-Event-ID 重放。

HTTP 提交前发生的校验、准入或执行器失败使用 HTTP 错误。HTTP 已提交后发生的失败在
`started` 之后使用 error 终态，不修改 HTTP 状态。若 HTTP 已提交但 `started` 本身发送
失败，则终止连接并清理，不发送裸 error，也不尝试修改 HTTP 状态。成功路径先原子提交
SUCCEEDED 和 Turn，再由单一发送路径发出 done；done 网络发送失败时业务仍为成功，
但前端不得显示完整接收。

HTTP 状态固定为：

- 400：非法结构、输入或 ID。
- 403：CSRF 或首版安全拒绝。
- 404：会话或 Run 不存在、已过期。
- 409：重复 Run、幂等冲突、会话忙、历史或 Run 配额耗尽。
- 413：请求体超限。
- 429：全局会话或执行容量耗尽。
- 503：执行器不可用。

其他 HTTP 错误使用有限稳定的 ProblemDetail code，不暴露原始聊天内容。

### TTL 与资源边界

| 项目 | 批准值 |
|---|---:|
| 输入 | 500 code points |
| 输出 | 2000 code points |
| 请求体 | 16 KiB |
| SSE 客户端累计读取 | 32 KiB |
| 全局 worker | 2 |
| 每会话执行槽 | 1 |
| 等待队列 | 0 |
| 全局 Conversation | 32 |
| 每会话成功 Turn | 20 |
| 每会话累计 Run（包含取消/失败） | 40 |
| 全局 Turn / Run | 640 / 1280 |
| 单会话成功历史文本 | 50000 code points |
| 空闲 TTL | 30 分钟 |
| 清理周期 | 60 秒 |
| 执行 deadline | 10 秒 |
| Emitter / 浏览器超时 | 15 秒 / 15 秒 |
| Nginx 代理超时 | 20 秒 |

32 KiB 是客户端累计读取上限。服务端保留现有每 chunk 最多 32 code point 的分段和
2000 code point 输出上限：合法成功流最多为 1 个 started、63 个 chunk、1 个终态，
共 65 个业务事件。F-04 必须用 UUID、序号和控制字符 JSON 转义验证实际最坏序列化体积
不超过 32 KiB，并测试事件数量边界；不提前调整上限。

最近一次已接收 Run 的开始或终结更新会话活动时间；重复、非法和拒绝请求不刷新。访问
时立即判定过期，定时扫描每 60 秒回收整个会话及其历史、Run 和幂等记录。活动执行及
未退出 worker 所属会话不删除。准入前可以清理过期对象，仍满则 429，不驱逐有效会话。
达到成功 Turn 或累计 Run 上限要求 New Chat，不自动裁剪或摘要。

服务端只保留必要终态和幂等元数据，避免重复历史及终态后长期保存失败部分输出或帧。
浏览器展示、请求缓冲和事件读取同样有界。启动时验证 Duration、固定上限和组合关系；
非法配置不得启动。

### 前端、安全与未知结果

UI 展示多轮、New Chat、Stop/Stopping（F-05）、完成、取消、失败、未知、会话过期和
容量错误。使用同步 ref 防止双击准入；每个异步操作携带会话/Run 身份，迟到 chunk、
error 或 finally 不得修改新会话状态。清理 reader、timer 和 AbortController，并区分
主动 Stop、超时与卸载。服务端成功但前端缺失完整输出时不得显示为完整接收；断线提示
后续上下文可能包含服务端已提交历史，用户可 New Chat 获得确定上下文。不恢复、重放或
自动重试。

继续仅允许本地合成数据并保留 Host、Origin、CSRF、无 CORS、安全文本渲染和真实网络
隔离。UUID 不是认证，不提供多用户隔离。普通日志不得记录聊天内容或 nonce，ID 不放入
URL 查询。不得引入访问真实模型或任意外部地址的能力，不降低首版安全门禁。

### 实现与版本门禁

F-04 修复 SSE sequence/runId/done 校验、CRLF 跨读取边界、配置组合和失效的发布文档
状态，并确定性处理断开、超时和异常下的 Future 注册、取消及物理退出。F-04 不提供用户
Stop，但不得留下已知 worker 或容量泄漏。

F-05 在此模型上增加 Cancel API、Stop UI、完整终态竞争、物理退出和容量恢复；不重写
F-04 的会话或历史模型。F-06 核验候选和正式 Release 制品身份并统一逐文件 SHA-256
方案。最低竞争用例包括 Stop 与 complete 双顺序、Stop 与异常双顺序、Future 注册与
Stop、断开与完成、同 Run 并发、同会话不同 Run、TTL 与准入、executor 拒绝和终态后
迟到输出；使用 Clock、Latch 和可控执行器，不靠大量 sleep，不建设生产故障注入接口。

### LOCAL 验收矩阵

LOCAL 编号保持不变。下表 F-04/F-05 适用子断言已 DONE；F-06 独立版本验收不因前置任务
通过而自动 PASS。LOCAL-12 的最终 PASS 必须绑定 F-06 精确 Head、构建输入、逐文件哈希、
独立加载和真实 Nginx 运行证据。

| ID | F-04 子断言 | F-05 子断言与版本验收 | 当前状态 |
|---|---|---|---|
| LOCAL-01 | 连续成功多轮并由 Fake 使用成功历史快照；第三轮失败后第四轮只观察此前成功 Turn；不同会话隔离。 | 第三轮取消后的第四轮只观察此前成功 Turn；取消后继续。F-06 经真实 Nginx 回归。 | F-04/F-05 DONE |
| LOCAL-02 | 成功 Turn 恰好一次原子提交；准入后失败、deadline、断开零 Turn 提交。 | Cancel 获胜时零提交；成功已提交或先完成时不得撤销。 | F-04/F-05 DONE |
| LOCAL-03 | started 为首事件；runId/sequence/done.chunks 严格；UTF-8、CRLF 跨读取、截断和 EOF 协议负例；首段早于完成。 | cancelled/error 为唯一终态，Stopping 不得混淆 Completion；真实浏览器回归。 | F-04/F-05 DONE |
| LOCAL-04 | NOT_RUN；F-04 不实现独立 Stop。 | 输出中 Stop、明确终态、真实 worker 退出和容量恢复；JUnit + E2E。 | F-05 DONE |
| LOCAL-05 | 完成、异常、deadline、断开和 executor 拒绝竞争唯一终态。 | Stop 与 complete/异常双顺序、Future 注册与 Stop、终态后迟到输出；完整竞争矩阵。 | F-04/F-05 DONE |
| LOCAL-06 | 同 Run 并发、同键同/异请求、不同 Run 同文本；拒绝不消费配额。 | 重复 Cancel 返回实际终态；未知/过期 Cancel 404，不创建墓碑。 | F-04/F-05 DONE |
| LOCAL-07 | 空闲过期、访问即失效、整体清理、活动会话保护。 | 活动 worker 或未退出执行槽所属会话不得被回收。 | F-04/F-05 DONE |
| LOCAL-08 | 会话、成功历史、Run、事件数、32 KiB 读取、输出、请求体、线程和时间上限。 | Stop/Stopping 缓冲和取消期间执行槽仍有界，容量仅在实际退出后恢复。 | F-04/F-05 DONE |
| LOCAL-09 | 旧会话/Run 回调隔离、双击准入、超时和未知流结果。 | Stop 早于准入、未知 Cancel、主动 Stop 与超时/卸载区分。 | F-04/F-05 DONE |
| LOCAL-10 | Host/Origin/CSRF、无 CORS、安全文本、日志约束、Fake 网络隔离 canary。 | Cancel 与 Chat 同等保护并覆盖安全负例。 | F-04/F-05 DONE |
| LOCAL-11 | 多轮、New Chat、会话过期/容量/历史错误及明确失败。 | 取消后继续、Stop/Stopping 和目标终态；Playwright 覆盖完整用户链路。 | F-04/F-05 DONE |
| LOCAL-12 | NOT_RUN；仅 F-06 版本验收。 | 精确 SHA、干净构建、逐文件哈希、移除候选标签后独立加载、真实 Nginx 启动停止及隔离。 | F-06 DONE / v0.0.2 RELEASED |

## v0.1.0 Minimal Chat（RELEASED / F-09 DONE）

### 范围与模式

v0.1.0 在已发布的 Local Chat 契约上接入一个受控真实 Provider、一种文本流协议和一个
经批准的模型，形成仅面向本地维护者和合成数据的 Minimal Chat。保留 Fake 默认、
临时多轮、New Chat、Stop、成功 Turn 原子提交、唯一终态、会话内幂等、TTL、有界内存、
同源 MVC/SSE 和现有本地防护。

- Fake 是默认模式，继续使用确定性合成输出，不读取真实凭据或访问外部模型。
- Stub 是真实 HTTP 协议的本地确定性替身，使用 internal 网络和 dummy key；它不是
  mock bean，也不是第二个生产 Adapter。
- Live 默认关闭，只在显式模式和单独授权下启动；受控 Live 能力不等于日常真实产品调用。

不接入多个 Provider、多协议、多模型或用户选模；不读取真实私有数据、不开放外部用户、
不接受任意 URL、不在浏览器保存密钥、不执行自动工具、不自动重试/fallback/replay。
持久化、身份认证、永久预算、Attempt、恢复、RAG 和 Agent 留待后续版本，不提前设计。

### 模型边界与生命周期

在现有 chat 包内提取一个应用所有的最小模型调用接口，只支持有序发送消息增量、返回
明确终态和 usage、关闭当前调用；不创建通用 Provider SPI。Fake 与选中的真实 Adapter
共用 ChatService、Store、执行任务和 SSE 路径。允许重命名 FakeChatService 或线程池等
实现细节，但不保留两套业务服务。框架不拥有历史、Run 或预算。

模型请求使用准入成功时的历史快照，按 user/assistant 顺序追加当前 user，并加上固定
合成 system prompt。取消、失败和未知结果不进入历史。网络 I/O 在业务锁外执行。

Run 的首个合法终态转换胜出，只有 RUNNING 可以授权新输出。授权后在途 chunk 可以晚到，
但前端取消确认后不再追加。Cancel、断开和 timeout 回调不得等待网络发送或 worker。
取消句柄与执行任务必须握手，并处理以下竞争：取消早于注册/派发、连接尚未返回响应头、
流中读阻塞、迟到完成。只有 transport 实际结束且 worker 退出，或确认 worker 从未启动，
才释放容量。不能把 `Future.cancel`、异步任务完成标记或 HTTP Cancel 响应当作物理退出。

若异步 transport 不能证明实际终止，不另造无界回调队列。总 deadline 使用单调时间；
连接、首字节或读取空闲限制不能替代总时限。只使用标准客户端取消/close 和必要的有界
定时机制，不能新增锁等待。

### 框架准入

当前技术栈为 Java 21、Spring Boot 4.2.0 和 Spring MVC。Spring AI 2.1.0 是与 Boot
4.2.x 对应的正式候选，但兼容不等于准入；优先小型低层 ChatModel 试验，不启用 memory、
advisor 或 tool 自动循环。成熟 HTTP/SSE 客户端作为对照，建议 Spring WebClient +
显式配置 Reactor Netty，只用于出站，不迁移 MVC。最多保留两个比较候选。

F-07 准入结果已确定：Spring AI 2.1.0 因无法区分明确 `[DONE]` 与 EOF 而淘汰；
WebClient + Reactor Netty 为唯一生产技术路径。生产依赖只保留 `spring-webflux` 与
`reactor-netty-http`，决策和测试证据见 [F-07 准入记录](../F-07-ADMISSION.md)。

F-08 候选已把 Fake/Stub/Live 接入同一生命周期：默认 Fake；Stub 只接受固定 internal
HTTP host 与 dummy key；Live 必须从只读 grant/DeepSeek API key 文件构造，并固定
`https://api.deepseek.com/chat/completions`、模型 `deepseek-flash`、thinking disabled、
连接/读取/总 deadline、最多 4 次物理调用、4096/512 Token、0.10 USD 和 15 分钟上界
fail-closed。预算在派发前保守预留，拒绝不调用下游；前端只读取模式、超时和固定 fixture。
runtime grant 必须显式绑定 `allowedFixtures` 和 `deadline`。允许列表必须非空、唯一
且全部属于服务端批准 fixture；UI 只显示该列表，服务端拒绝列表外的 fixture。grant
deadline 必须与 `app.chat.deadline` 完全一致，否则 Live 启动失败。该约束编号为 B-04。
本地 Stub 已通过真实 Nginx、首段、多轮、usage、取消/socket 退出、物理请求计数和外网
隔离。受控 Live 已通过真实首段、多轮、取消/容量回收、物理计数、known/unknown usage
及 Provider 平台记录确认；实际账单金额仍为 `UNCONFIRMED`。

候选若隐藏显式终止证据，不能证明物理请求次数、取消或有界读取，依赖内部 API，需要
额外代理解析或自制响应式框架，直接淘汰。若同协议两者均不合格，暂停并提报备选，不无限
试验。只合入一个选中生产 Adapter，不保留落选依赖或框架对照平台。具体选型、依赖版本
锁定、许可和安全反馈仍需另批。

真实 HTTP Stub 必须验证实际 POST、完整角色顺序、首段早于结束、finish reason 与明确
终止标记、usage unknown、半流/断开、异常码、429、连接/读/总超时、Cancel、物理请求
计数，以及零隐藏 retry/redirect/工具调用。Fake 与 Stub 的构建和运行测试均须验证外部
模型网络隔离。

### 流协议、分段与终态

对 DeepSeek Chat Completions 文本协议，只有同时满足一条 choice、纯文本、`finish_reason`
为 `stop` 且出现明确 `[DONE]`、输出非空，才允许 SUCCEEDED。`length`、
`content_filter`、`tool_calls`、异常终止、缺少终止标记的 EOF、非法帧和半流均不是成功。
DeepSeek 通常在最后一个内容块附带 `usage`，现有 usage-only chunk 解析继续保留兼容；
usage 缺失不推翻已证实正常文本终态，但费用为 UNKNOWN。`: keep-alive` 注释和空行可出现在
任意事件之间，不得作为业务事件、成功输出或 deadline 重置依据。不能把 EOF 或 SDK
onComplete 等同于明确协议终止。变更协议需重新确定同等终止证据。

真实首个非空增量尽早发送；之后累计到 32 code points 再发，最后合法完成时 flush 尾块。
Unicode 不拆代理对；失败或取消只保留已经送达的部分内容，不强制 flush 未授权文本。
首块可以短，因此最多 64 个 chunk，加 started 和终态共 66 个事件；Fake 仍最多 65 个。
前端 chunk 校验、文档和最坏体积测试同步到该上限。上游每个 token 不直接转发为下游事件。
没有新增 UI heartbeat 协议。

保留 `started`、`chunk`、`done`、`cancelled`、`error` 事件及 `runId`、`sequence`、
`done.chunks`。实际序列化最坏情况仍必须不超过 32 KiB。`done` 可增加最小 usage 对象，
表达 known/unknown 及输入/输出 Token；cancel/error 可仅显示 usage unknown。Fake 使用
N/A，不伪造真实 Token。UI 显示模式、合成数据限制和实际/未知用量，不建设费用账单页面。

上游设计边界为每帧 32 KiB、解压后累计 256 KiB、最多 1024 个事件，三者独立于浏览器
SSE 上限。超限立即取消并失败，不能完整读入后才检查；具体客户端实际内存限制需实测。

### 资源与时间边界

v0.0.2 已批准的资源值继续保留：输入 500 code points、输出 2000 code points、请求
16 KiB、浏览器 SSE 累计 32 KiB、会话 32、每会话 20 个成功 Turn/40 个 Run、TTL 30 分钟。
Fake 执行/Emitter/浏览器/代理现有 10/15/15/20 秒边界不放宽。

Live 设计基线为执行/Emitter/浏览器/代理 30/35/40/45 秒，全局 Live 并发 1、零队列；
连接超时 5 秒、上游空闲 10 秒、总时限 30 秒。读取不能重置总截止时间。Stub 使用可控
短时限。模式配置必须同时覆盖前端、后端和代理，并由一个只读安全配置响应或等效机制
让 UI 知道模式与超时，不暴露 endpoint、密钥或任意请求参数。这些 Live 数值是待实测的
设计基线，不是可用性或费用保证。

### API、错误与前端行为

保留现有 `GET /api/chat/nonce`、`POST /api/chat` 和 `POST /api/chat/cancel`。模式、
有限 usage 与终态继续通过既有 SSE 路径表达，不新增 Provider 代理或通用模型 API。

只有明确的准入拒绝才能映射为 REJECTED；代理 502/504 等无法确认是否派发的结果必须为
UNKNOWN。UNKNOWN 后禁止继续当前会话，用户必须 New Chat 获得确定上下文；合法上游错误为
FAILED，历史不提交。取消确认后忽略迟到显示，但流解析和身份隔离仍需继续到有界结束。
浏览器不自动重试或恢复。

UI 更新模式标识、合成数据限制、Stop/Stopping、取消后的竞态结果、UNKNOWN 后的
New Chat 要求，以及 known/unknown 用量。任何异步回调都必须携带并校验会话/Run 身份，
不得修改新会话状态。

### Live 安全与预算

Fake、Stub 和 CI 保持真实外网隔离；默认不读取/注入真实凭据，不开放外网模型出口。
Stub 在 internal 网络内由可控 HTTP 服务供真实 Adapter 调用，使用 dummy key。正式发布
默认 Fake-only 启动。Live 应使用显式 Compose 配置和单独生命周期，应用不直接加入任意
公网，优先标准受限出站代理/既有防火墙，仅批准 host:443、TLS 验证、禁重定向和直连绕过；
只有实际拓扑验证 allow/deny 后才能启用。固定服务端 HTTPS host/path 和 model，浏览器
不提供这些值。维护者通过受控只读 secret 文件注入，只有 Live 进程可读；秘密不得进入
Git、日志、CI、Docker build、截图或发布包。

Live UI 只接受维护者批准的固定合成 fixture，由服务端校验，使用成功历史和模型生成的
非私有文本；拒绝任意用户输入、私有文件和真实订单。保留 loopback、Host/Origin、
CSRF 和无 CORS；nonce/UUID 不是认证。不得宣称 `store=false` 等于零保留。

Live 设计上界为单进程、单次人工启动、有效期 15 分钟、最多 4 次实际 Provider POST、
每次输入不超过 4096 Token、输出不超过 512 Token、总预算 0.10 USD、默认 1 个 Live
worker。Provider、endpoint、模型和 thinking 已固定；该 grant 仍须为具体调用单独书面
批准 `allowedFixtures`、`deadline`、次数、Token、金额/币种、有效期、执行 SHA/制品和
注入方法。
费用按 DeepSeek 官方高峰期非缓存费率（输入 2 元/百万 Token、输出 8 元/百万 Token）
估算，并采用保守汇率下限换算为 `0.0000003` / `0.0000012` USD/Token；不要求精确
tokenizer 或供应商内部协议开销证明。4 次物理调用的本地保守预留为 0.0073728 USD。
本地预算和 usage 不是供应商绝对扣费保证；实际费用仍以供应商账单核对。

每次发送前在短锁内预留调用次数和保守费用；未派发的本地明确拒绝不消耗次数；一旦派发，
取消、超时或 UNKNOWN 都不退次数；unknown usage 按保守预留占用，不当零。观察到超预留
或额外物理请求时停止 Live。无隐藏 retry/redirect/auth refresh/fallback/自动工具调用。
进程内预算不能防止重启后重复授权；不得自动重启或复用旧 grant，退出即作废。若需要跨
进程强制总预算，本版不能开放 Live。真实费用以供应商实际计费记录核对；本地取消不保证
远端停止计费。CI 禁止 Live。

### Win10/Docker Live 执行门禁

Docker Desktop 在 Win10 上不能仅靠容器网络名或 Windows Firewall 进程规则证明按容器的
目标 allowlist。v0.1.0 的最小实现是一个专用 Nginx stream gateway，不使用 VM：

- App 只加入 internal `fake-only` 网络，没有 `provider-egress` 或其他公网网络。
- App 通过静态 host mapping 把 `api.deepseek.com` 指向 gateway；gateway 自身不带该
  alias，使用 Docker DNS 解析真实 Provider，启动和门禁均须排除解析到 gateway 的自循环。
- gateway 双网连接 internal 与独立 `provider-egress` 网络，只按 SNI
  `api.deepseek.com` 将原始 TLS 字节透传到 `api.deepseek.com:443`。其他 SNI 缺失或
  不匹配时映射到本地拒绝端口，其他 gateway 端口不监听。
- 不终止 TLS，因此 App 仍执行主机名和证书校验；gateway 不持有 Provider 凭据。
- 单一固定 upstream、`proxy_next_upstream off`，不保留任意目标代理、上游重试、
  动态 CONNECT、fallback 或第二出口。gateway 及其固定配置是信任边界。

无凭据门禁由 `scripts/verify-live-egress.ps1` 执行，不启动 Live App、不读取真实 Key、
不带 Authorization、不发模型 POST。实际检查包括：独立 control 网络 canary 可达；
internal probe 访问 canary、其他外部 IP/端口失败；App 路径解析到 gateway；gateway 对
Provider 的解析不等于自身；无凭据 `api.deepseek.com:443` HEAD 经端到端 TLS 成功；
其他 SNI、缺失 SNI 和 gateway 其他端口失败。验证失败或出现自循环时不得发送模型请求。

gateway access log 按 TLS stream session 记录接受的网络连接及 SNI/upstream，但不能看到
TLS 内部 HTTP 方法，也不能证明某连接承载 Provider POST。连接数与模型 POST 数必须分开：
模型 POST 数以 App 在派发前维护的预算计数为准；gateway allowed-SNI upstream 连接数是
独立网络证据。WebClient 对每个请求发送 `Connection: close`，因此正式 Live 在完成全部
网络探针后建立新的日志基线，每次派出 POST 应新增一个网络连接；若 gateway 计数少于
App 派发计数，或出现 App 无法解释的额外 allowed-SNI 连接，立即停止。redirect、retry、
fallback 和 auth refresh 必须为 0。连接建立前失败时 gateway 计数可为 0，但本地预算已
占用，仍不得补发。

宿主机凭据变量固定为 `RAGENT_NEXT_KEY`，不保留旧变量 fallback。
`scripts/check-live-key-presence.ps1` 只验证存在性，不读取或输出值/长度。实际运行时，
Compose 日志只允许声明 `ragent-next-key.environment: RAGENT_NEXT_KEY`，由 Compose 在
运行时生成容器内只读 `/run/secrets/ragent-next-key`；不得产生临时 Key 文件。Key 不得
进入 shell 历史、日志、CI、仓库、报告或命令行参数。

### 实施时处理的基线问题

- V1：所有非 2xx 不能统一当作明确准入拒绝；区分可确认拒绝与 UNKNOWN。
- V2：Cancel 不能先判断后访问一个已过期对象；补充访问即过期及 Clock 测试。
- V3：配置较小全局 Turn 上限时不能只靠单个会话锁忽略并发成功槽预留；做最小修复，
  或移除/约束冗余配置。
- V4：终态后的输出授权与网络送达必须分离，LOCAL-02 的成功/取消胜负、固定分段和实际
  事件上限同步本次合同。
- V5：Fake 执行异常清理与 MVC 官方建议存在待验证差异；通过相关生命周期路径验证，
  在未复现前不单独重构。

不重写现有状态模型，不修改旧 Tag。Java/npm 包版本仍为 0.0.1 系列，v0.1.0 发布身份
采用 `RAGENT_VERSION`；若候选验证要求改变 JAR 名称或构建输入，随候选说明，不为版本
语义单开任务。

### MIN 验收矩阵

F-09 最终验收已完成：FIRST、LOCAL、MIN-01–12 均通过。MIN-11 使用
F09-LIVE-003-B/F09-LIVE-004 的实际 Provider 与 App-path 平台记录；MIN-12 使用已发布
v0.1.0 Tag/Release 及同一已验制品。供应商账单金额不冒充已知数据。

| ID | 通过条件 |
|---|---|
| MIN-01 | 模型框架兼容、许可/漏洞和最小准入实验完成，有明确唯一选择及证据；真实 HTTP Stub 不是 mock bean。 |
| MIN-02 | 实际请求包含成功历史快照、固定模型和合成数据；失败/取消不进入历史；首段早于终止。 |
| MIN-03 | 正常终止、末尾 usage/独立 usage-only、未知 usage 通过；SSE keep-alive 注释不产生业务事件；截断/EOF/非法帧/空输出/length/tool_calls 等不得假成功。 |
| MIN-04 | 429/5xx/连接/半流/redirect/取消不产生第二次物理请求；未知结果不盲重试；明确拒绝与 UNKNOWN 区分。 |
| MIN-05 | 取消先后、连接/读阻塞、deadline、断开和成功竞争正确；终态独立于网络，实际退出后才一次释放容量。 |
| MIN-06 | 上游帧/累计/事件、下游 66/32 KiB、Unicode、历史 Token、总 deadline、执行和内存全有界。 |
| MIN-07 | Fake/Stub/CI 外网拒绝且 Stub 可达；Live 只经批准目标可达；Host/Origin/CSRF/16 KiB 生效，secret 不泄露。 |
| MIN-08 | 按物理调用预留次数/Token/费用；预算不足不派发；未知不退还；grant 到期拒绝，重启不自动授权。 |
| MIN-09 | UI 展示模式、真实增量、取消后继续、UNKNOWN 需 New Chat、known/unknown 用量和合成边界；真实 Nginx 场景通过。 |
| MIN-10 | FIRST/LOCAL 适用回归通过；Fake-only 部分按模式区分且安全防护不放宽；新增依赖扫描 fail-closed。 |
| MIN-11 | 实际 Live 有精确授权和制品证据，覆盖真实首段、多轮、取消/容量回收、物理次数、用量/费用及未知边界。 |
| MIN-12 | 精确 Main CI、同一已验制品/Tree、SOURCE、逐文件哈希、独立加载/运行/停止及发布说明；无 Live 正式版禁止。 |

局部 JUnit/协议 Stub/Vitest 优先；真 Nginx E2E 增加一个主链路或扩展现有场景，不扩张
大规模浏览器矩阵。不做真实 Live 自动测试。生命周期测试使用有界 timeout 和线程栈诊断；
同类问题两轮未关闭则暂停并简化。覆盖率报告不设比例门槛。OSV 继续解析、SBOM 和实际
扫描集合 fail-closed，依赖变化不得继承旧扫描证据。

### 任务顺序与剩余决策

任务顺序固定为 F-07 框架准入与最小模型边界 → F-08 受控 Minimal Chat → F-09 正式验收
与发布。F-07/F-08/F-09 均 DONE；v0.1.0 Tag/Release 已按独立授权发布。
部署未获授权，发布不构成部署或 SLA 承诺。

已固定的事实包括：DeepSeek Provider、`api.deepseek.com/chat/completions` endpoint、
`deepseek-flash` 模型、thinking disabled、高期非缓存费率估算、受限 Nginx TLS 网关和
只读 secret 流程。实际 Live grant 每次仍须单独批准。若要求改变协议、资源、安全或费用合同，须提交实证、
最小替代方案和影响，由维护者决定，不能降低门禁。

## v0.2.0 Reliable Chat（第五轮设计 / v0.2.0 已发布 / REL-01–12 PASS）

以下合同来自已批准的第五轮最终设计 Rev.1。F-10/F-11/F-12 已实现并合并，F-13 专项
Live 验收已完成并通过独立复审；PR #33 已合并，发布后 CI `48923769004` 5/5 PASS，
v0.2.0 已正式发布（REL-01–12 PASS），未部署。具体 URL 和 JSON 以当前实现为准。

### F-12 核定与实现（已合并）

2026-12-11 根据 DeepSeek 官方
[Models & Pricing](https://api-docs.deepseek.com/quick_start/pricing/) 与
[Chat Completions API](https://api-docs.deepseek.com/api/create-chat-completion/) 核定：

- 唯一 endpoint 为 `https://api.deepseek.com/chat/completions`，`deepseek-flash`
  当前对应 `DeepSeek-V4.1-Flash-1017`，上下文长度 1M，最大输出 384K；产品合同仍采用
  更小的本地资源上界。
- 请求固定 `stream=true`、`stream_options.include_usage=true`、
  `thinking.type=disabled`。官方以 SSE data-only 帧流式返回，最后 token usage 附在
  `[DONE]` 前最后一个 choice 上；usage 可包含 `prompt_cache_hit_tokens` 与
  `prompt_cache_miss_tokens`。收到非空 usage 时必须完整校验 prompt/completion、命中/
  未命中、total 及重复缓存字段的一致性；完全未收到 usage 才是普通 unknown。
- 费率快照采用官方高峰非缓存保守值：缓存命中输入 USD 0.006/百万 Token、未命中输入
  USD 0.30/百万 Token、输出 USD 1.20/百万 Token。本地估算不声明等于供应商实际账单。
- F-12 统一资源为输入 8,000 code points、输出 16,000 code points、输入 Token
  32,768、输出 Token 4,096、请求体 128 KiB、Live deadline 120 秒、Session 空闲
  30 分钟；Live 并发保持 1、单会话并发 1、零等待队列。
- 持久 `live_grant` 绑定 PRODUCT 环境、非敏感普通文本数据政策、目标/模型、生效/到期、
  累计调用/费用上界、单次 Token、deadline、缓存命中/未命中/输出费率快照和
  `budget_scope`。全部 PRODUCT Grant 使用唯一 `product-global` 域，共享累计调用、费用、
  unknown 和全局异常门；研发 `STUB_SYNTHETIC` 授权与 PRODUCT 授权在派发事务中强制隔离。
- V5 migration 增加 `revoked_at`、一致性约束和不可更新触发器，将 REVOKED Grant 固化为
  终态；撤销后不能恢复、追加额度或重新派发，必须新建授权。
- 旧 Live grant 文件、进程内 `ChatCallBudget` 和可绕过持久预算的入口已移除。真实调用
  只能经 T2 持久预留、T3 唯一终态和 T4 幂等结算；单次 unknown 保留预留但不冻结全部
  Live，超预留、异常用量或证据不一致冻结授权并要求显式维护处理。
- 对话增加 `mode` 并纳入账户查询与上下文读取；Fake/Stub 历史不会进入 Live 上下文。
  上下文先计入 System Prompt 与当前输入，再从最近成功 Turn 向前选择连续完整窗口；
  Provider 请求使用与实际 HTTP 发送相同的 JSON 序列化字节，并在 128 KiB 上限内从最旧
  完整 Turn 开始缩减，System/current 不可容纳时派发前拒绝。
- UI 使用 `react-markdown@10.1.0`（MIT），禁用原始 HTML、自动外部图片和危险链接协议；
  支持代码块复制、手动重命名、首条成功消息有界标题，以及模式、授权、到期、估算费用、
  未释放预留、unknown 数和“供应商账单 UNCONFIRMED”展示。
- PostgreSQL 备份使用 `pg_dump` custom format；恢复使用独立数据库和 `pg_restore`。
  恢复流程冻结 PRODUCT 授权、恢复遗留 Run 为不自动派发的终态、保留 unknown 预留和
  实例占用标记，并要求维护者显式处理 unknown/异常后再开放 Live。

### 行为合同 D1–D11 摘要

- D1 身份认证：标准 Session 认证（见 [ARCHITECTURE](../ARCHITECTURE.md)）；用户名、
  密码与成熟 PasswordEncoder（BCrypt 优先，具体实现按标准能力核定）；登录失败保护
  有界；现有 nonce 防护可在证明标准认证和 CSRF 提供等效安全边界后简化，不要求长期
  维持重复机制。
- D2 私有数据隔离：每个私有资源操作按服务端认证身份验证所有权；跨账户会话列表/查询、
  发送、取消、重命名、删除及 Run 查询均拒绝；建议其他账户私有资源统一返回 404，避免
  存在性泄露。正式验收至少使用两个独立账户。模型 Key 和预算全局共享，不做用户级计费。
- D3 持久数据模型：六实体 Account/Conversation/Turn/Run/Attempt/LiveGrant 及关系见
  [ARCHITECTURE](../ARCHITECTURE.md)。数据库保护用户名唯一、会话所有权、Run 唯一且
  不可重复派发、每成功 Run 至多一个 Turn、会话内顺序唯一、每 Run 至多一个 Attempt；
  关键状态/金额/Token 有非空及范围约束。不持久保存失败输入、取消后部分回答、SSE
  chunk、原始模型响应和完整模型请求日志；删除会话删除聊天正文与标题，必要无正文执行
  记录、幂等标识与费用记录独立保留，不得因级联删除恢复费用额度。
- D4 业务状态与幂等：RUNNING 只能成功转换到 SUCCEEDED/CANCELLED/FAILED 一个终态，终态
  不可反转；SUCCEEDED 与完整 Turn 原子提交。独立判断本地业务结果、Provider 执行结果
  （未派发/已知完成或失败/未知）、usage（known/unknown）、费用、浏览器接收状态及物理
  资源退出；UNKNOWN 不混入 Run 业务终态；Stop 获胜不代表 Provider 未执行或未收费。
  同一有效会话内已接收 Run ID 不得再次派发；重复请求可返回冲突，由客户端查询持久结果；
  旧请求不得隐式重建已删除会话。
- D5 短事务及模型派发：T1 接收 Run（认证、所有权、幂等、容量及上下文检查，持久
  RUNNING）；T2 派发准入（再次检查 Run、授权、期限及预算，持久创建唯一 Attempt 并
  预留额度，确认事务提交成功后才允许调用 ModelClient.start()）；T3 模型网络执行
  （复用 WebClient、增量及取消生命周期，不持长事务或业务锁，竞争唯一业务终态）；
  T4 费用及物理收尾（幂等结算或保留未知预留，实际 transport 与 worker 退出后才释放
  容量）。派发前事务提交失败或结果不确定时禁止派发；Provider 结果不确定时禁止自动
  重新调用；成功 Turn 已提交而 done 未送达时查询数据库；usage 未持久结算时保留原预留。
  只保证本地业务原子性和应用侧同一 Run 不重复派发，不承诺跨 PostgreSQL/Provider
  分布式 exactly-once；禁止隐藏重试、fallback、auth refresh 或隐式工具调用。
- D6 持久 Live 授权：唯一真实 Provider 路径沿用 `https://api.deepseek.com/chat/completions`、
  `deepseek-flash`、thinking disabled（F-12 须核实当前可用性/规格/费率）。以一个有效
  的产品运行授权为主，持久绑定目标、数据政策、生效/到期时间、累计调用次数、单次
  Token、费用上限及费率、deadline、状态；可撤销，异常可冻结。Fake 默认；Live 须显式
  启动、存在有效授权、预算和受限网络出口，并通过恢复检查；正常重启可恢复有效授权，
  无需重复申请实验 grant；撤销立即阻止新派发，不承诺已被 Provider 接受的请求立即停止
  收费。研发实验仍单独批准精确目标、合成数据、次数、Token、费用及期限，不借用产品
  授权。
- D7 持久预算：全应用共享预算。可用额度 = 授权额度 - 已结算费用 - 未释放预留。每次
  真实派发前以数据库短事务原子预留，预算不足拒绝；known usage 按授权费率快照估算
  幂等结算；unknown usage 持续占用保守预留，维护者根据可靠证据显式处理；单次未知费用
  不必冻结整个 Live，只要余额覆盖后续请求且无安全异常；超预留、额外请求或异常用量
  冻结 Live 并人工处理。重启、会话删除、账户删除、授权续期不得隐式清零累计消费及
  未知预留。本地估算不是供应商实际账单或绝对费用保证。
- D8 上下文与资源管理：持久历史和模型上下文分离；先计入 System Prompt 及当前输入，
  再从最近成功 Turn 向前选择可完整容纳的连续历史，最后按时间顺序发送；不截断单个
  Turn、不自动摘要；失败、取消、部分结果不进入成功上下文。固定合成 System Prompt
  演进为简洁的普通聊天 System Prompt 并计入预算。明确取消会话空闲 30 分钟自动删除
  机制：持久会话不因空闲、退出登录或重启删除；账户、会话、历史、Run 元数据及数据库
  占用仍需有界，达到容量上限优先明确拒绝并提示维护，不静默淘汰历史或有效幂等记录。
- D9 API 与产品体验：延续 REST + POST SSE + fetch/AbortController；保留 started、
  chunk、done、cancelled、error 核心语义、runId/sequence/上限及唯一终态校验。增加
  认证状态、登录退出、会话列表/新建/详情及分页历史/重命名/删除、Run 状态查询和模型
  模式/预算状态能力。具体 URL 和 JSON 不在本稿冻结；独立会话创建可替代原
  newConversation 语义，不要求旧 API 客户端兼容。不迁移 WebSocket，不建通用订阅、
  Event Store、SSE 逐事件重放。安全 Markdown 禁止原始 HTML、自动加载外部图片和代码
  执行；链接安全协议及显式用户操作；代码复制使用浏览器标准能力；默认标题取首条成功
  用户消息的有界截取，可手工重命名，不调用模型生成标题。
- D10 异常恢复与单实例：Stop/页面断开与成功竞争唯一终态，取消获胜则零 Turn；成功提交
  但 SSE 未送达→查询并恢复完整成功 Turn；重启发现 RUNNING 且无可能派发 Attempt→
  FAILED（确定未派发）；有可能派发 Attempt→FAILED（Provider 结果未知）；已终态保留；
  未结算或未知费用保留保守预留；数据库不可用拒绝新派发；数据不一致或预算异常禁止
  Live。启动时先迁移、检查一致性及恢复遗留 Run，再开放 Chat；恢复须幂等，不自动重跑、
  不恢复部分生成、不继续旧后台任务。上下文确定、旧执行实际结束且额度允许后，用户可
  在同一会话明确发起新 Run，不再因 provider_unknown 永久冻结会话。保持 Compose 单实例，
  验证 PostgreSQL 标准互斥保护（advisory lock 候选）适用性；替换实例须确认旧应用和
  transport 已停止。
- D11 迁移、备份和恢复：Flyway 版本迁移，不修改已发布 migration；备份使用 PostgreSQL
  标准 pg_dump/pg_restore，备份前停止新 Live 派发并完成执行收尾；备份包括账户、会话、
  历史、Run、Attempt、授权；备份不进 Git、CI 日志或 AI 上下文；实际恢复到独立数据库
  验证登录、历史、隔离、预算及迁移。从备份恢复后旧 Live 授权必须冻结或失效，维护者
  确认已发生费用及授权一致性后重新显式授权；正常重启无需重新授权，旧备份恢复需要。
  由受支持的备份恢复流程强制执行；不声称数据库能够识别宿主绕过流程的任意磁盘快照
  回滚。

### 候选参数与验证机制（未冻结）

单实例、Live 全局并发 1、单会话并发 1、执行等待队列 0 已批准。以下扩大值为候选，不是
最终运行合同：

| 参数 | v0.1.0 | v0.2.0 候选 |
|---|---:|---:|
| 输入字符上限 | 500 | 8,000 |
| 输出字符上限 | 2,000 | 16,000 |
| 输入 Token 上限 | 4,096 | 32,768 |
| 输出 Token 上限 | 512 | 4,096 |
| 请求体 | 16 KiB | 128 KiB |
| 总 deadline | 30 秒 | 120 秒 |
| Session 空闲期限 | 无认证 | 30 分钟 |
| Live 全局并发 | 1 | 1（保留） |
| 单会话并发 | 1 | 1（保留） |
| 执行等待队列 | 0 | 0（保留） |

原有 SSE/chunk、Provider 帧与累计读取、事件数量、字符、JSON 转义、UTF-8、上下文、
请求体、Token 及预算相互关联，必须共同核定，而非只扩大 UI。候选字符数不保证任何同
长度输入都通过 Token 校验。表中 Session 空闲期限仅指登录 Session；持久会话不因空闲、
退出登录或重启删除（见 D8）。

| 核定事项 | 时机 | 依据 |
|---|---|---|
| PG/JDBC/Flyway 兼容版本 | F-10 引入前 | 官方文档、依赖、实际构建 |
| Testcontainers 与 CI 环境 | F-10 | 真实 PG 集成测试 |
| 账户/会话/历史/分页/存储及 Run 保留上限 | F-10 相关功能前 | 容量分析、边界测试 |
| 物理 Schema、约束、事务隔离 | F-10/F-11 对应功能前 | SQL 设计、真实 PG 验证 |
| 单实例保护、异常退出 | F-11 | 重复启动、断连、恢复测试 |
| DeepSeek 模型可用性/规格/费率 | F-12 | 官方公开资料 |
| Token 保守估算 | F-12 | 合成输入、Stub、边界分析 |
| SSE 帧、事件、缓冲、读取上限 | F-12 | 最坏体积、真实流式测试 |
| Markdown 依赖及安全行为 | F-12 | 许可、依赖、XSS 负例 |
| 实际 Live 授权数值 | F-13 | 维护者专项批准 |

能用公开文档、Fake、Stub、真实 PG、本地测试解决的问题不申请真实模型调用。未核定的
依赖版本、物理 Schema、资源参数、模型规格和费率不得标为已验证。本次文档同步仅记录
验证机制，不执行实施阶段核定、下载依赖或新模型实验。

### 第四轮合同继承与替代

| 第四轮合同 | 第五轮处置 |
|---|---|
| F-07 框架选型 | 保留，不重新研究 |
| Fake 默认、Stub 隔离 | 保留 |
| 单 Provider、受限出口 | 保留 |
| 唯一终态、物理退出 | 保留 |
| 成功历史原子提交 | 保留，以数据库事务实现 |
| 禁止自动 retry/fallback | 保留 |
| 两个固定合成 fixture | 产品模式取消 |
| 仅合成数据 | 研发保留，产品扩大至非敏感普通文本 |
| 15 分钟、4 次 POST、0.10 USD | 持久有界授权替代 |
| 进程内预算 | 持久预算替代 |
| 会话空闲 TTL | 持久会话合同替代 |
| 刷新即丢失会话 | 持久结果查询替代 |
| UNKNOWN 必须 New Chat | 确定上下文后允许继续 |
| 旧资源数值 | 统一重新核定 |

FIRST、LOCAL、MIN 历史 PASS 仍为原版本事实，不回溯修改。第五轮执行受影响的历史回归；
已被替代的旧断言标明替代关系，不要求同时满足冲突合同。不得提前宣布新版 PASS。

### REL 验收矩阵（v0.2.0 RELEASED；REL-01–12 PASS）

| ID | 必须通过的合同 | 主要任务 | 状态 |
|---|---|---|---|
| REL-01 | 认证、退出、禁用、Session 失效、本地安全 | F-10 | F-10 实现已合并；v0.2.0 发布验收 PASS |
| REL-02 | 双账户资源隔离、全部私有操作越权负例 | F-10 | F-10 实现已合并；v0.2.0 发布验收 PASS |
| REL-03 | 真实 PG、会话与历史持久化、删除 | F-10 | F-10 实现已合并；v0.2.0 发布验收 PASS |
| REL-04 | 自由文本、多轮窗口、增量、Markdown、复制、重命名 | F-12 | F-12 已合并 main `311e00b`；候选单元/集成/Fake E2E 通过；v0.2.0 发布验收 PASS |
| REL-05 | Stop、断开、唯一终态、成功原子提交、物理退出 | F-11 | 候选证据已收敛；v0.2.0 发布验收 PASS |
| REL-06 | 持久幂等、重复请求及禁止自动重新派发 | F-11 | 候选证据已收敛；v0.2.0 发布验收 PASS |
| REL-07 | 派发前持久预留、幂等结算、预算拒绝 | F-11 | 候选证据已收敛；v0.2.0 发布验收 PASS |
| REL-08 | 未知费用、异常冻结、持久授权、撤销及到期 | F-11/12 | F-11/F-12 持久授权、费率、撤销、续期、unknown 与冻结候选测试通过；F-12 已合并；v0.2.0 发布验收 PASS；正式产品 Live 仍未开放 |
| REL-09 | 断线、崩溃、重启、持久结果恢复 | F-11 | 候选证据已收敛；v0.2.0 发布验收 PASS |
| REL-10 | Fake/Stub 隔离、Live 出站限制与产品安全 | F-12 | Fake/Stub E2E、外网隔离和受限 TLS gateway 候选通过；F-12 已合并；F-13 专项 Live 已完成；v0.2.0 发布验收 PASS |
| REL-11 | Flyway、实际备份恢复及旧预算保护 | F-12 | V1–V5 迁移链及 V5 撤销终态防护；实际 PG17、pg_dump/pg_restore 异库恢复与旧授权冻结候选证据绑定原 checkout；F-12 已合并；v0.2.0 发布验收 PASS |
| REL-12 | 专项真实 Live、完整回归及正式发布制品 | F-13 | Live 场景 PASS（8/50 调用、known usage 501/29、settled USD 0.0001851、UNKNOWN 预留 USD 0.0041382）；体验另增 14 次调用仅有聚合证据，最终 Grant REVOKED（累计 32/100、UNKNOWN 7、报告费用/预算 USD 0.030340224/1.40，未清算）；PR #33 已合并，发布后 CI `48923769004` 5/5 PASS；v0.2.0 RELEASED，未部署 |

### F-11 实例所有权实现边界

- 正常启动先取得 PostgreSQL session advisory lock，再在持锁连接创建的独立
  `ragent_runtime.instance_occupancy` 单行记录中原子登记实例 UUID。已有未解除占用时，
  新实例不执行 Flyway、RunRecovery 或业务开放。
- `chat_run.instance_id` 持久保存 Run 所属实例。T1/T2 在短事务中锁定占用记录并核对
  当前实例身份；advisory lock 意外释放不会自动转移所有权。
- STARTING 与 READY 均检测失锁。迁移/恢复阶段之间重新核实锁和实例 UUID；`markReady`
  不能从失效状态恢复。
- 正常停止先关闭 T1 准入、取消已有执行、等待 transport/worker 和记账完成，再删除自身
  占用并释放锁。任一步无法确认时保留占用。
- 异常占用只能由维护者确认旧 Web 实例及 transport 已停止后，以精确 UUID 通过
  `release-instance` 维护命令解除；该操作不删除 Run、Attempt、预算、历史或 Grant。
- T2 提交后、实际发送前若失锁已感知则零发送；若失锁在发送前尚未被感知，请求按可能
  派发保守记录，不假定零费用且不自动重发。PostgreSQL 与 Provider 之间没有原子 fencing。
- 本地执行许可是进程内公平读写锁：T1、T2 与 `ModelClient.start` 取得读取许可后先检查
  READY/锁健康，再执行最终边界；失锁立即关闭新许可并发布 LOST，正常停止和 CLOSED
  转换先关闭新许可并取得写许可等待已获胜短临界区结束。Guard 状态监视器始终在取得
  相应执行许可后进入，禁止反向获取或读锁升级。停机使用同一单调 deadline 约束写许可、
  worker drain 与最终占用释放；超时后仍保持新许可关闭，现有取消尽力执行且占用保留。
  T1/T2 许可覆盖事务模板直至实际提交结果返回；启动许可覆盖 `start` 的实际订阅/派发并
  返回，不覆盖 T3 网络等待、完整流读取或 T4 收尾。已获胜的启动边界按可能派发处理；失锁
  后仍执行现有 transport 取消和 T4 结算/未知预留保留。
- 数据库短事务锁顺序为占用记录 `FOR SHARE` → 可选准入 advisory lock → 账户记录 →
  Conversation/Run → Grant → Attempt。本地执行许可不嵌套数据库长事务，T3/T4 不持有
  读取许可，避免把网络生命周期包入全局临界区。

在现有测试体系内增长：单元测试（状态、预算、上下文、SSE/前端）；Testcontainers 真实
PG（事务、约束、权限、并发、迁移、恢复）；Fake/Stub 浏览器 E2E（真实 Nginx、认证、
历史、多轮、Stop、恢复）；专项真实 Live（少量合成调用、Provider 记录及费用证据）。
不以 H2 或 Mock Repository 证明 PG 事务；优先现有 Clock、Latch、Stub，不新增生产
故障注入 API。增量必须在生成完成前可见。正式发布要求完整当期验收、适用历史回归、
实际运行制品和真实有界 Live 证据；旧 SHA 不证明新候选；必需 FAIL/NOT_RUN 阻断发布；
Live 未获验证不得宣称正式 Reliable Chat 已完成。

## v0.3.0 Basic RAG（Chat 必要增量）

第六轮设计 Rev.1 已获维护者批准；RAG 权威合同集中在 [RAG](RAG.md)，本节只记录 Chat 侧
必要增量与边界。设计批准时 RAG-01–12 全部 NOT_RUN、F-14–F-17 全部 NOT_STARTED；
当前任务状态以 [ROADMAP](../ROADMAP.md) 与实际 Issue/PR 为准（F-14 本地准入见
[F-14-ADMISSION](../F-14-ADMISSION.md)）。

- 用途 CHAT/RAG 与既有 FAKE/STUB/LIVE 运行模式正交，不新增 ChatMode；RAG 会话固定绑定
  一个知识库，用户新建会话时显式选择用途。
- RAG Run 复用 T1–T4、唯一终态、SSE 协议、Stop/取消、断开恢复、持久预算与单实例合同；
  在 T1 与 T2 之间增加本地查询 Embedding、授权向量检索与 Evidence Gate。Gate 不通过
  直接拒答，是合法成功结果且不创建生成 Attempt；检索异常、超时、撤权不能伪装为拒答。
- 实际 Prompt（System Prompt、问题、证据、协议开销）计入保守预算；原始问题与实际
  Prompt 区分，避免污染历史、标题及幂等。每轮独立检索，不自动把历史回答或证据加入新
  Prompt；全流程共用总 deadline，不重置生成时限。
- 结构化引用：服务端为每次检索建立有限证据编号，绑定文档 ID、精确版本 ID、Chunk ID、
  原文位置与证据正文，编号一致贯穿 Prompt、SSE、历史和 UI；模型只能引用给定编号，
  服务端解析校验，不接受模型自造来源。成功 Turn、引用关系与 Run 成功终态原子提交；
  非法引用不能成为正式成功回答，临时 SSE 内容不等于已验证。
- Live RAG 需要现有单一有效产品 Grant 增加明确 RAG 用途与数据政策，继续共用
  `product-global` 费用范围；发起时明确提示问题及检索原文将发送外部 Provider。设计/
  文档批准不等于开启 Live。
