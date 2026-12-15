# 版本路线与技术引入时机

版本代表用户可见能力；实际任务状态以 GitHub Issue/PR、Git 和 CI 为准。只细化当前版本；以下远期内容是方向与进入条件，不是已冻结的详细设计或时间承诺。不得把未来验收标为已通过。

## 1. 版本路线

| 版本 | 交付 | 进入该版本前详细规划 | 退出底线 |
|---|---|---|---|
| v0.0.1 First Chat | 浏览器一问一答 Fake 增量聊天 | 初始化、首轮 Chat 与隔离 | 首段早于结束、完整文本、基本错误/有界执行、本地访问与 Fake 隔离、E2E、可运行包 |
| v0.0.2 Local Chat | 临时多轮、取消、失败显示 | 内存会话、Run、事件、幂等和 TTL | 唯一终态、取消与异常竞争、历史与有界状态、浏览器回归 |
| v0.1.0 Minimal Chat | 一个受控真实 Provider 的本地合成聊天 | 基于真实 Chat 契约做框架准入、网络/费用边界 | Stub 契约及实际有界 Live 证据，完整本地 Chat 回归；无 Live 仅明确 Fake RC，不宣称正式 v0.1.0 |
| v0.2.0 Reliable Chat | 认证、私有会话、持久化、预算、恢复、备份 | 第五轮 Rev.1 已批准：D1–D11、F-10–F-13、REL-01–12、参数验证机制 | REL-01–12 全部适用 PASS、适用历史回归、实际运行制品与有界专项真实 Live；未就绪不开放真实产品调用 |
| v0.3.0 Basic RAG | 上传 TXT/Markdown、摄取、向量检索、带引用问答 | 第六轮 Rev.1 已批准：D1–D10、F-14–F-17、RAG-01–12、技术准入与候选参数 | 授权过滤、原子激活、失败清理、更新/删除/撤权、可定位引用、拒答、真实 PG 与实际授权实验 |
| v0.4.0 Advanced RAG | 策略对照与检索优化 | 第七轮 Rev.1 已批准（`ROUND_7_DESIGN_APPROVED`，方案 B）：AR-D1–D10、评估/晋级、候选参数、F-18–F-21、ARAG-01–10 | Recall/MRR/NDCG、引用/拒答、延迟/费用；报告负结果，不为达标降低 ACL |
| v0.5.0 Basic Agent | 单 Agent、只读知识和模拟订单工具 | 框架试验、限步预算、工具参数与授权、任务集 | 有界执行、拒绝越权、取消和失败、任务成功以实际事实评估 |
| v0.6.0 Reliable Agent | MCP、审批、沙箱写操作、恢复、记忆 | 副作用、信任边界、审批绑定、checkpoint/记忆 | 一次性审批、未知写结果不盲重试、恢复重新授权、隔离/更正/删除、Eval |
| v1.0.0 Integrated Platform | RAG/Agent 在统一平台协同 | 综合演示、部署、回归及研究评价 | 综合权限/预算/Eval、可重复交付与实际恢复，不承诺 HA/SLA |

进入下一版本先由 ChatGPT 根据上一版本真实代码、体验、证据和风险细化范围；维护者批准后才同步权威文档及创建近期 Issue。不阻断与某项外部授权无关的安全工作，但不跨越必需合并/发布门槛。

## 2. 版本状态与当前任务

状态（2026-12-12）：v0.0.1 First Chat、v0.0.2 Local Chat 和 v0.1.0 Minimal Chat
已发布。v0.0.1 发布基线
main 为 `842ee35587f90c179e7c2455a89ca66bb8657192`；F-01、F-02、F-03 DONE。
v0.0.2 的 F-04、F-05、F-06 DONE，`v0.0.2` Tag 和 GitHub Release 对应的发布源码为
`28b0088781d08938257284d9d593d25d57c5b21d`，尚未部署。v0.1.0 的 A-H 设计合同已批准；
F-07 已从 main `c6e405407420a0cc68768c26272f5da6d3d18945` 合并并 DONE。F-08 已实现
Fake/Stub/显式 Live 配置、固定合成 fixture、预算和 UI，并从 main
`9e087f2684295532ba25dd42560df4c5126798ee` 合并、DONE。v0.1.0 发布源码为
`06e00c2e7e1a95000f4495728e48ec1794f240a0`，Tag `v0.1.0` 指向同一 commit/tree。
专用 Nginx TLS 透传 gateway、无凭据 allow/deny、受控 Live、输出中 Stop、容量回收和
app-path 平台记录均已验证；MIN-11 与 MIN-12 关闭。实际供应商账单金额保持
`UNCONFIRMED`。发布未部署。任务和验收事实以实际 Issue/PR、Git、CI 和发布制品为准。

v0.2.0 Reliable Chat 第五轮最终设计审批稿 Rev.1 已获维护者批准
（`ROUND_5_DESIGN_APPROVED`）：接受产品范围、D1–D11、F-10–F-13、REL-01–12 验收及
参数验证机制。F-10 已通过 PR #27 合并到 main
`1ce5d7729d0abb7f23411c9ac0f8a62fe14113e7`，F-10 任务 DONE。F-11 已通过 PR #29
合并到 main `b5ce4fdc79df6910a00c9e974a8140db858f1421`。F-12 已通过 PR #31 squash merge
合并到 main `311e00b85c3c5a26ffcf7c12dcea2efee15698ec`，DONE，Issue #30 已关闭。
F-13 已按维护者 72 小时授权于 2026-12-12 完成专项 Live 验收并通过独立只读复审；
PR #33 已合并到 main `dd85adbd0adddb3f307f1bf4dc9dc3a60611f4f3`，发布后 CI
`48923769004` 5/5 PASS，REL-01–12 PASS，独立复审无阻断；v0.2.0 Tag/Release 已发布，
未部署。专项 Live Grant 已撤销、Key 已删除、默认模式恢复为 Fake。

v0.3.0 Basic RAG 第六轮最终设计审批稿 Rev.1 已获维护者整体批准
（`ROUND_6_DESIGN_APPROVED`）：接受产品范围、D1–D10、F-14–F-17、RAG-01–12 验收、
最小技术准入与候选参数。设计批准时两项技术候选均未通过准入，全部新增验收为
`NOT_RUN`，F-14–F-17 均为 `NOT_STARTED`。pgvector 已随 F-14 合并到 main
`546a2b983936c0dcc1bb73f4a168412a5a605c21` 并完成本地准入
（见 [F-14-ADMISSION](F-14-ADMISSION.md)）；Ollama 已随 F-15 合并到 main
`4c96f62ca457fb776d5d95148808dc426ee8160b` 并完成实际准入
（见 [F-15-ADMISSION](F-15-ADMISSION.md)）。F-16 已通过 PR #39 squash merge 到 main
`041e8584f237e4e80b5b8995a27efa1d161b21f2`，源分支保留供回退；F-17 已通过 Issue #41
完成，PR #42 已合并，`v0.3.0` Tag 和 GitHub Release 已发布。实际任务状态以 Issue/PR
和发布资产为准。详细合同见 [RAG](design/RAG.md)。

v0.4.0 Advanced RAG（2026-12-14）：第七轮设计审批稿 Rev.1 已获维护者批准
（`ROUND_7_DESIGN_APPROVED`，方案 B）。设计批准时 F-18–F-21 为候选任务
`NOT_STARTED`（未创建 Issue/PR/分支），ARAG-01–10 全部 `NOT_RUN`，v0.4.0 未开始
实施；全部新增算法、数值与参数均为候选，未核定不冻结。v0.3.0 保持
`RELEASED / NOT_DEPLOYED`；F-17 历史证据（Run2 原始自动 `FAIL`、Scorer V2 离线复核
与维护者人工决定）原样保留，不继承为本期 PASS。详细合同见
[ADVANCED-RAG](design/ADVANCED-RAG.md)。

2026-12-15 收束更新：F-18 Advanced RAG Research & Eval 已完成（Issue #45），维护者
接受最终结论 `KEEP_DENSE_NO_PROMOTION_GATE_PASSED` 及独立审查 PASS。冻结校准结果中，
BM25-only 与 Dense+BM25 RRF 均未通过既定晋级门禁，因此不晋级、不冻结参数；生产检索
保持现有精确 Dense Top-5 不变。F-19 延后，等待维护者提出并批准 Rev.2 设计；F-20–F-21
未启动，其他 ARAG 项不因 F-18 或本报告自动记为 PASS。详细证据见
[F-18 最终研究报告](F-18-FINAL-RESEARCH-REPORT.md)。

| ID | 状态 / 前置 | 任务与退出条件 |
|---|---|---|
| F-01 | DONE | 最小初始化：新独立仓库、固定工具链可构建、Wrapper/锁文件、基本测试与 CI 实际运行，README 记录命令。 |
| F-02 | DONE | Fake Chat 首版纵向切片：按 [CHAT](design/CHAT.md) FIRST 契约实现 UI → API → Fake → SSE → UI，并完成本地防护、网络隔离和首个 Playwright E2E。 |
| F-03 | DONE | v0.0.1 验收与发布：精确候选构建、依赖/秘密检查、浏览器与隔离回归、实际运行制品和启动/停止说明；Tag/Release 已单独批准。 |
| F-04 | DONE | 临时多轮与最小 Run：内存 Conversation/Turn/Run、Fake 成功历史、幂等、TTL、资源边界和前端多轮/New Chat 已合并；F-04 适用子断言通过，main CI 通过。 |
| F-05 | DONE | 独立取消与生命周期：Cancel API、Stop/Stopping、完整终态竞争、物理 worker 退出和容量恢复、历史一致性、前端异步隔离、安全负例及真实 E2E 已合并；精确 main CI 通过。 |
| F-06 | DONE / v0.0.2 RELEASED | 版本验收与发布准备：完整 LOCAL 与适用 FIRST 回归，依赖漏洞/许可/秘密门禁，精确源码与构建输入，实际制品、逐文件 SHA-256、独立加载和真实 Nginx 验证。Tag/Release 已单独批准并发布；未部署。 |
| F-07 | DONE | 框架准入与最小模型边界：已淘汰 Spring AI 2.1.0，确定 WebClient + Reactor Netty；统一 Fake 与 Adapter 的 ChatService、Store、执行和 SSE 路径，完成明确终止、无重试、不可重置 deadline、有界读取、取消与真实 transport 退出及适用错误映射。已合并到 main `c6e405407420a0cc68768c26272f5da6d3d18945`。 |
| F-08 | DONE | 受控 Minimal Chat：Fake 默认、Stub 和显式 fail-closed Live 模式、安全拓扑、只读 secret、固定合成 fixture、预算、取消/超时、UI 模式和 usage 已合并；Stub via Nginx、物理请求计数及外网隔离通过，精确 PR CI 与增量独立审查通过。真实 Live 未启动（MIN-11 由 F-09 完成并 PASS）。 |
| F-09 | DONE / v0.1.0 RELEASED | 正式验收与发布：FIRST/LOCAL/MIN-01–12 完成，受控 DeepSeek Live 与平台记录确认，v0.1.0 Release 已发布；未部署。实际供应商账单金额保持 `UNCONFIRMED`。 |
| F-10 | DONE | 认证与持久聊天基础已从 PR #27/审查 Head `2532059710bac6de88a9e05e6a43190b0612d089` 合并；提供 Spring Security Session、账户隔离、PostgreSQL 持久 Conversation/Run/Turn、认证会话管理和持久结果查询。 |
| F-11 | DONE | PR #29 已合并到 main `b5ce4fdc79df6910a00c9e974a8140db858f1421`；提供持久 Attempt、T1–T4、派发前预留、known/unknown 费用、幂等结算、单实例和重启恢复。 |
| F-12 | DONE | Reliable Chat 产品化：持久产品授权、单一真实执行路径、自由文本、安全 Markdown、代码复制、重命名、预算展示、资源参数、上下文隔离、V4/V5 迁移和备份恢复；已通过 PR #31 合并到 main `311e00b85c3c5a26ffcf7c12dcea2efee15698ec`。 |
| F-13 | DONE / v0.2.0 RELEASED | 正式验收与发布：完整 REL、适用历史回归、独立审查、专项 Live、精确 Main 与实际制品。REL-01–11 非 Live PASS；REL-12 Live 场景 PASS；PR #33 已合并到 main `dd85adbd0adddb3f307f1bf4dc9dc3a60611f4f3`，发布后 CI `48923769004` 5/5 PASS；v0.2.0 Tag/Release 已发布，未部署。 |
| F-14 | DONE | Knowledge Foundation：pgvector 准入、Knowledge 数据模型、知识库、文件上传/原文查看及权限隔离；PR #35 已合并到 main `546a2b983936c0dcc1bb73f4a168412a5a605c21`，源分支保留供回退。 |
| F-15 | DONE | Ingestion & Retrieval：PR #37 已合并到 main `4c96f62ca457fb776d5d95148808dc426ee8160b`；Ollama 准入、分块、Embedding、原子激活、更新删除、授权检索与恢复完成，源分支 `f-15/ingestion-retrieval` 保留。 |
| F-16 | DONE | Grounded RAG Chat：Issue #38 已关闭；PR #39 已合并到 main `041e8584f237e4e80b5b8995a27efa1d161b21f2`。RAG 会话、固定 Workflow、引用格式与拒答、执行生命周期、产品授权、账户切换隔离、前端体验和独立增量审查完成；语义回答正确率留给 F-17/RAG-11；源分支 `f-16/grounded-rag-chat` 保留供回退。 |
| F-17 | DONE / v0.3.0 RELEASED | Basic RAG Release：Issue #41；PR #42 squash merge 到 main `3930857bcae2bd3ab406df23a4cc4e2376f78c7e`，完整 CI `49212020892` 6/6 PASS。F-17D RAG-01–12 候选验收闭合；RAG-09 clean-SHA 退出恢复、RAG-12 备份/浏览器 `9/9`、RAG-10 egress 均有精确证据；RAG-11 保留原始 Run2 `FAIL` 与 V1/V2，并由独立维护者决定批准人工候选关闭。`v0.3.0` 已发布，未部署。 |
| F-18 | DONE | Advanced RAG Research & Eval：Issue #45；完成冻结合成校准、最简/平衡算法对照、错误归因与负结果报告。维护者接受 `KEEP_DENSE_NO_PROMOTION_GATE_PASSED` 及独立审查 PASS；BM25-only 与 Dense+BM25 RRF 未晋级，生产 Dense 不变。F-19 延后至 Rev.2 设计。 |

F-14–F-18 与 RAG-01–12 的状态随 Issue/PR 与验收证据更新；上表为最近一次文档同步时的
实际状态，不构成实施或操作授权。

F-01 是短准备工作，不是 Bootstrap 版本。初始仓库尚未存在时允许经明确授权提交并推送基线；首个代码任务采用分支与 PR。没有远端/CI 时如实记录缺口并请求明确替代方案，不能以长期本地闭门开发代替计划。F-04 开工前已先合并 v0.0.2 文档交接；v0.1.0 文档交接合并只形成 F-07 进入门禁，不构成框架试验、代码实施、依赖引入、Live、验收、合并或发布授权。即使文档合同已同步，仍须维护者另行授权 F-07。

### v0.1.0 已批准合同基线

- 范围是一个受控真实 Provider、一种文本流协议、一个经批准的模型，用于本地合成
  Chat。Fake 保持默认；Stub 是真实 HTTP 协议的本地替身，不是第二个生产 Adapter。
  不提前建设持久化、身份认证、永久预算、Attempt、恢复、RAG 或 Agent。
- F-07 已按准入证据淘汰 Spring AI 2.1.0，确定 WebClient + Reactor Netty 为唯一生产
  技术路径；只保留一个生产 Adapter，落选依赖和框架对照平台已移除。F-09 将唯一
  Provider 固定为 DeepSeek，endpoint 为 `https://api.deepseek.com/chat/completions`，
  模型为 `deepseek-flash` 且显式关闭 thinking；不保留双 Provider 路径。
- 现有 ChatService、Store、Run、执行和 SSE 生命周期由 Fake 与真实 Adapter 共用，
  不创建通用 Provider SPI。终态、事件送达和物理 worker/transport 退出是不同事实；
  网络 I/O 不持业务锁，容量只在确认实际退出后释放。
- Live 设计上界为单进程单次人工启动、15 分钟、最多 4 次物理 Provider POST、
  每次输入 4096 Token、输出 512 Token、总预算 0.10 USD、并发 1、零队列。该上界不是
  调用授权。费用按 DeepSeek 官方高峰期非缓存费率（输入 2 元/百万 Token、输出
  8 元/百万 Token）估算，并以保守汇率下限换算为 grant 费率；
  `inputUsdPerToken=0.0000003`、`outputUsdPerToken=0.0000012`。不要求精确 tokenizer
  或供应商内部协议开销证明；4 次物理调用的本地保守预留为 0.0073728 USD。本地预算
  不等于供应商绝对扣费保证。具体受限出口、secret 注入和有效期仍须专项批准。
- B-04 正式定义为 runtime grant 对允许 fixture 和总 deadline 的绑定：grant 必须显式
  列出已批准 fixture，并声明与运行时 `app.chat.deadline` 一致的总 deadline；服务端
  只向模型发送 grant 允许的 fixture，缺失、重复或未批准 fixture 均 fail-closed。
- 执行顺序固定为 F-07 → F-08 → F-09，任务状态逐项授权。正式 v0.1.0 必须有实际
  有界 Live 证据；无证据只能申请明确 Fake RC。Tag、Release 和部署分别批准。

详细 Chat 行为、协议、安全与验收矩阵以 [CHAT](design/CHAT.md) 为准。上述合同不代表
实现事实；框架准入结果、真实调用能力和验收状态不得由文档自动继承。

### v0.2.0 已批准合同基线（第五轮 Rev.1；v0.2.0 已发布 / F-01–F-13 DONE / REL-01–12 PASS）

- 已批准合同 D1–D11：D1 身份认证（Spring Security 标准 Session、成熟 PasswordEncoder、
  禁用/重置后旧 Session 失效）；D2 私有数据隔离（服务端认证身份验证所有权，跨账户
  私有资源拒绝）；D3 持久数据模型（PostgreSQL、Spring JDBC、Flyway；
  Account/Conversation/Turn/Run/Attempt/LiveGrant 六实体）；D4 业务状态与幂等
  （RUNNING 唯一转终态，已接收 Run ID 不重复派发）；D5 短事务与模型派发（T1–T4，
  先提交 Attempt 与预留再 ModelClient.start()，不承诺跨系统 exactly-once）；D6 持久
  Live 授权（唯一 Provider 路径与模型沿用 F-09 基线，F-12 须核实）；D7 持久预算
  （共享预算，known 幂等结算、unknown 保守预留）；D8 上下文与资源管理（System Prompt
  计入预算，最近成功 Turn 连续窗口；取消会话空闲 30 分钟自动删除机制，持久会话不因
  空闲/退出登录/重启删除，容量有界）；D9 API 与产品体验（REST +
  POST SSE 延续，认证与会话管理能力，安全 Markdown；具体 URL/JSON 不冻结）；D10 异常
  恢复与单实例（启动恢复遗留 Run，不自动重跑）；D11 迁移、备份和恢复（Flyway、
  pg_dump/pg_restore，恢复后旧 Live 授权冻结或失效）。详细合同以
  [CHAT](design/CHAT.md) 为准。
- 旧合同替代：进程内预算→持久预算；15 分钟/4 次 POST/0.10 USD→持久有界授权；会话空闲
  TTL→持久会话；刷新即丢失→持久结果查询；UNKNOWN 必须 New Chat→确定上下文后允许
  继续；两个固定合成 fixture→产品模式取消；仅合成数据→研发保留、产品扩大至非敏感
  普通文本；旧资源数值统一重新核定。FIRST/LOCAL/MIN 历史 PASS 仍为原版本事实，不回溯
  修改；被替代旧断言标明替代关系，不要求同时满足冲突合同。
- 候选参数未冻结：输入/输出字符、Token、请求体、总 deadline、Session 空闲期限等扩大
  值为候选，须按核定事项在对应任务前验证；单实例、并发 1、零队列已批准。未核定的
  依赖版本、物理 Schema、资源参数、模型规格和费率不得标为已验证。
- 前置与退出门禁：F-10 前置为权威文档同步完成并通过独立审查；各任务退出条件见任务
  表；REL-01–12 验收矩阵与参数验证机制见 [CHAT](design/CHAT.md)。正式发布要求完整
  当期验收、适用历史回归、实际运行制品和有界真实 Live 证据；必需 FAIL/NOT_RUN 阻断
  发布；合并、发布与部署仍分别单独批准。

### v0.3.0 已批准合同基线（第六轮 Rev.1；设计批准时 F-14–F-17 NOT_STARTED、RAG-01–12 NOT_RUN）

- 已批准合同 D1–D10：D1 知识权限与数据政策（账户私有知识库、服务端所有权授权、授权
  过滤进入数据库检索条件；合成数据与明确授权的非敏感公开资料，私有/敏感禁止）；D2
  文件上传与存储（同一 PostgreSQL 保存原始字节与元数据，严格 UTF-8、TXT/Markdown
  白名单，文件名不作路径，不绕过现有 128 KiB 请求体保护）；D3 文档版本与索引（四实体
  1:N、唯一有效版本指针、版本内容不可变、同一短事务原子切换）；D4 摄取执行与恢复
  （固定解析→分块→Embedding→原子激活，全局一个摄取槽，重启不自动重发，纳入实例
  生命周期）；D5 Embedding 与向量检索（Ollama CPU-only 候选、原生 `/api/embed`、
  pgvector 精确 cosine Top-K、模型身份绑定、固定 internal 服务）；D6 固定 RAG Workflow
  （显式 CHAT/RAG 用途与 FAKE/STUB/LIVE 正交，T1→本地 Embedding→授权检索→保留全部
  Top-K 合法证据→T2→T3→T4；无词汇、固定相似度或二次相关性 Gate，空证据直接拒答）；
  D7 引用与拒答（服务端有限证据编号、模型只能引用给定编号、非法引用不得成为正式成功
  回答、无证据拒答是合法成功，有候选但不足由模型拒答或说明）；D8 更新删除
  撤权与历史（历史引用保留旧版本、删除不开放旧原文、撤权竞争语义、迟到摄取不得复活）；
  D9 Live 授权与费用（复用 T1–T4/UNKNOWN/冻结/不可逆撤销，单一 ACTIVE Grant 增加明确
  RAG 用途，继续共用 `product-global`）；D10 资源边界（资源必须有界；F-14 已实施限制
  为当前运行硬上限；F-15 参数已随准入核定为当前硬上限，均非长期容量承诺）。
  详细合同以 [RAG](design/RAG.md) 为准。
- 最小技术准入：pgvector（PG17 兼容、V1–V5 前向迁移、JDBC 向量查询/事务、实际备份
  恢复、版本锁定）与 Ollama（CPU-only 加载、固定模型身份/digest、检索质量、OOM、
  Compose 共存、取消/实际退出、外网隔离）。候选可用性目标：热模型单问题 ≤3 秒、冷启动
  并完成单问题 ≤30 秒、20 个典型 Chunk 摄取 ≤120 秒；非实测、非预先 PASS，不自行转向
  云端 Embedding 或本地生成。
- 最小 Eval：固定合成中英文手册/FAQ（建议 10–15 份、40 问），候选目标 Hit@5 ≥90%、
  回答正确率 ≥85%、无答案拒答率 ≥90%，准入阶段核定；报告分子、分母与失败案例，安全及
  数据完整性用确定性硬门禁。
- 顺序任务 F-14 → F-17，每个任务一个 Issue、一个任务分支、一个聚焦 PR，按风险独立
  审查；技术准入嵌入实际任务，不额外建设平台。版本级 RAG-01–12 以实际验收证据为准
  （设计批准时全部 NOT_RUN）；候选参数未核定不冻结，现有 Chat 已批准参数不随意扩大；
  合并、发布、部署、真实外部模型调用分别单独批准。

### v0.4.0 已批准合同基线（第七轮 Rev.1 / 方案 B；设计批准时 F-18–F-21 NOT_STARTED、ARAG-01–10 NOT_RUN）

- 目标：保留 v0.3.0 完整产品体验，提高相似实体、同义改述、跨片段/跨文档互补事实和
  长条款的知识回答质量；固定 RAG 独立于未来 Agent。方案 A（最简）为研究对照，方案 B
  （有界 BM25 + Dense + RRF，按错误归因选用分块/轻量重排/证据组织）已批准，方案 C
  （全量扩展）延后。
- 增量合同 AR-D1–D10 仅对 v0.3.0 RAG D1–D10 做明确获批的检索策略增量修订，不覆盖其
  安全、资源及可靠性要求。正式产品仍每轮独立检索、单次查询 Embedding、无额外模型、
  最终 Evidence 上限 5、公开 limit 1–5，无新增常驻服务/模型、无 ANN/ES。
- 候选参数未核定：BM25 `k1=1.2`、`b=0.75`、正值 IDF（以当前合法单库 Chunk 集合计算
  DF/N/avgdl）；RRF `k=20`、权重 `1:1`；Dense 与词法候选 Top-10/20 → Chunk 身份去重 →
  RRF → 最终 Top-5；EXP-07 精确 cosine Top-5 为不变对照。简单词法与 BM25 使用相同
  分词，文件名加权仅作独立消融变量。
- 评估与晋级（AR-D9）：历史集回归；建议新校准 24 问、独立 holdout 40 问（32 可答 /
  8 无答案）、独立安全 6 例；holdout 由维护者另行生成和封存，实施者校准时不可读。
  候选晋级规则：校准集至少恢复一项真实遗漏且不牺牲关键互补事实；独立 holdout 至少
  恢复 2 道基线未完整覆盖的可答题，且 All-Evidence 总数不下降、无新关键事实漏失。
  小样本只报告观测差异，不宣称统计显著性。
- 候选任务顺序 F-18 → F-21（未创建 Issue/PR）：F-18 Advanced RAG Research & Eval
  （不接生产，真实本地 Embedding 另批）；F-19 Hybrid Retrieval（仅实施被选中且批准的
  策略）；F-20 Evidence Quality Optimization（条件任务，无收益取消）；F-21 Acceptance
  & Release（发布/部署独立审批）。每个任务一个 Issue、一个分支、一个聚焦 PR。
- 设计批准与文档同步不构成 F-18 实施、Git 写入、Issue/PR、真实模型、Live、合并、
  发布或部署授权；详细合同与 ARAG-01–10 见 [ADVANCED-RAG](design/ADVANCED-RAG.md)。

## 3. 引入时间表（阶段，不是日历工期）

| 内容 | 最早引入 / 触发条件 | 不提前做 |
|---|---|---|
| Git、GitHub、Issue、PR | F-01，从初始化开始 | Projects 大看板、远期 backlog |
| Actions、分支保护 | F-01 首个可构建 PR；CI 首次通过后核实计划能力并配置保护 | 自动审批、无法满足的真人审批 |
| Java 21、Maven Wrapper、Spring Boot/MVC、React/TS/Vite | F-01，官方兼容性和实际构建确认版本 | 全链路 WebFlux、空模块 |
| PowerShell 7 | 预检，作为 Windows 操作环境 | 自建后台管理器；官方 Wrapper 内部引导不改 |
| Compose | F-02 首个受控运行与隔离测试，F-03 验证制品 | PG/pgvector、宿主进程监管 |
| Fake、最小模型边界、SSE、UI | F-02 | 通用 Publisher、Run 引擎、真实模型 SDK |
| 本地访问防护、Fake/CI 运行网络隔离 | F-02 首次 demo 前；F-01 若运行任何模型测试也须先隔离 | 以 profile 标志代替隔离 |
| JUnit、Vitest、lint/typecheck、秘密检查 | F-01，首个对应功能/首次提交前 | 零测试假绿 |
| Playwright | F-02 第一个真实浏览器场景 | 提前建设未来 E2E |
| 依赖漏洞/许可检查 | 首次引入依赖做基础检查；F-03 前自动化 | 未核实依赖风险 |
| JaCoCo / 前端覆盖率 | v0.0.2–v0.1.0，形成有效业务测试后 | 空洞百分比门槛 |
| 多轮、Run/事件/TTL、幂等 | v0.0.2 已批准设计，由 F-04 实施 | 持久执行、Attempt 和重放框架 |
| 独立 Cancel、Stop 与完整竞争 | v0.0.2 已批准设计，由 F-05 在 F-04 后实施 | 分布式取消和断线恢复 |
| WebClient + Reactor Netty 生产路径、真实 HTTP stub | v0.1.0 F-07 已选型并实现审查 | Spring AI/落选依赖、通用 Provider SPI、自建响应式框架 |
| Live Provider、次数/Token/费用边界 | v0.1.0 F-08/F-09，实际调用前安全及专项授权 | CI 自动 Live、自动重试/fallback、自动工具执行 |
| ArchUnit | 出现真实包边界时，最迟 v0.2.0 模块化实施前 | 未来空包与规则 |
| Spring Security | 首次本地访问防护需要时选用；正式认证 v0.2.0 | 自制认证协议 |
| PostgreSQL、Spring JDBC、Flyway、Testcontainers | v0.2.0，开始持久化功能 | 之前建库/表；H2 替代 PG 特有语义 |
| 预算持久化、物理 attempt、重启恢复、备份恢复 | v0.2.0，真实产品调用与发布前 | 未知结果重跑、自动接管 |
| 安全 Markdown 渲染、代码复制 | v0.2.0 F-12 产品化前 | 原始 HTML、自动加载外部图片、代码执行 |
| pgvector、文件、TXT/Markdown、固定分块、授权精确检索 | v0.3.0 F-14/F-15，技术准入后 | 提前验证向量库、PDF/OCR 全覆盖 |
| Ollama CPU-only 固定 Embedding（候选） | v0.3.0 F-15，技术准入后 | 云端 Embedding、本地生成模型、任意模型下载 |
| 改写、混合检索/RRF、精排、ANN（按实测） | v0.4.0 | 全策略强制上线 |
| Agent 框架试验、工具注册、Agent Eval | v0.5.0 | 多 Agent、通用编排 |
| MCP、审批、checkpoint、记忆 | v0.6.0 | 未验证高风险真实写操作 |
| Actuator/Micrometer、ADR | 实际观测需求或重大难逆决策出现时 | 监控集群、每项选择写 ADR |
| GitHub Release | v0.0.1、v0.0.2、v0.1.0、v0.2.0 已发布；部署均未批准 | 未经批准打 Tag/部署 |

K8s、微服务、Redis/MQ、通用工作流、GraphRAG、外部搜索集群均无预定引入点；真实需求与实验收益成立才另行批准。
