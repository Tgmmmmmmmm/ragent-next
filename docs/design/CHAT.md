# Chat — v0.0.1 基线与 v0.0.2 已批准设计

v0.0.1 First Chat 已发布，其合同由 FIRST-01–07 保留并继续用于适用回归。v0.0.2
Local Chat 的 A–H 设计已经维护者批准；F-04 已合并并完成适用子断言，F-05 实现候选
已完成适用子断言并等待独立审查。任务和验收事实以实际 Issue/PR、Git 与 CI 为准，
设计批准不等于合并或发布。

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

## v0.0.2 Local Chat（DESIGN_APPROVED）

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

LOCAL 编号保持不变。下表 F-04 适用子断言已 DONE；F-05 专属子断言在实现分支上为候选
PASS，仍待独立审查、合并审批和精确 main CI 才能 DONE。F-06 独立版本验收不因前置任务
通过而自动 PASS。

| ID | F-04 子断言 | F-05 子断言与版本验收 | 当前状态 |
|---|---|---|---|
| LOCAL-01 | 连续成功多轮并由 Fake 使用成功历史快照；第三轮失败后第四轮只观察此前成功 Turn；不同会话隔离。 | 第三轮取消后的第四轮只观察此前成功 Turn；取消后继续。F-06 经真实 Nginx 回归。 | F-04 PASS / F-05 candidate PASS |
| LOCAL-02 | 成功 Turn 恰好一次原子提交；准入后失败、deadline、断开零 Turn 提交。 | Cancel 获胜时零提交；成功已提交或先完成时不得撤销。 | F-04 PASS / F-05 candidate PASS |
| LOCAL-03 | started 为首事件；runId/sequence/done.chunks 严格；UTF-8、CRLF 跨读取、截断和 EOF 协议负例；首段早于完成。 | cancelled/error 为唯一终态，Stopping 不得混淆 Completion；真实浏览器回归。 | F-04 PASS / F-05 candidate PASS |
| LOCAL-04 | NOT_RUN；F-04 不实现独立 Stop。 | 输出中 Stop、明确终态、真实 worker 退出和容量恢复；JUnit + E2E。 | F-05 candidate PASS |
| LOCAL-05 | 完成、异常、deadline、断开和 executor 拒绝竞争唯一终态。 | Stop 与 complete/异常双顺序、Future 注册与 Stop、终态后迟到输出；完整竞争矩阵。 | F-04 PASS / F-05 candidate PASS |
| LOCAL-06 | 同 Run 并发、同键同/异请求、不同 Run 同文本；拒绝不消费配额。 | 重复 Cancel 返回实际终态；未知/过期 Cancel 404，不创建墓碑。 | F-04 PASS / F-05 candidate PASS |
| LOCAL-07 | 空闲过期、访问即失效、整体清理、活动会话保护。 | 活动 worker 或未退出执行槽所属会话不得被回收。 | F-04 PASS / F-05 candidate PASS |
| LOCAL-08 | 会话、成功历史、Run、事件数、32 KiB 读取、输出、请求体、线程和时间上限。 | Stop/Stopping 缓冲和取消期间执行槽仍有界，容量仅在实际退出后恢复。 | F-04 PASS / F-05 candidate PASS |
| LOCAL-09 | 旧会话/Run 回调隔离、双击准入、超时和未知流结果。 | Stop 早于准入、未知 Cancel、主动 Stop 与超时/卸载区分。 | F-04 PASS / F-05 candidate PASS |
| LOCAL-10 | Host/Origin/CSRF、无 CORS、安全文本、日志约束、Fake 网络隔离 canary。 | Cancel 与 Chat 同等保护并覆盖安全负例。 | F-04 PASS / F-05 candidate PASS |
| LOCAL-11 | 多轮、New Chat、会话过期/容量/历史错误及明确失败。 | 取消后继续、Stop/Stopping 和目标终态；Playwright 覆盖完整用户链路。 | F-04 PASS / F-05 candidate PASS |
| LOCAL-12 | NOT_RUN；仅 F-06 版本验收。 | 精确 SHA、干净构建、逐文件哈希、移除候选标签后独立加载、真实 Nginx 启动停止及隔离。 | NOT_RUN |

v0.1.0 及之后的真实 Provider、可靠持久化、重放和恢复仍按 ROADMAP 进入条件另行
细化与授权；在对应门禁完成前不得启用这些能力。
