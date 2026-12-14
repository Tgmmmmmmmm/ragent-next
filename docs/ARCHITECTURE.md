# 渐进架构

首选技术：Java 21、Spring Boot/MVC、Maven Wrapper、React/TypeScript/Vite。具体补丁版本、Node LTS、依赖和镜像在实际引入时核对支持、兼容性、许可与安全，并锁定；不要直接采用旧仓库的版本。F-07 已选定 WebClient + Reactor Netty；公共业务流和 MVC 入口保持不变，Spring AI 不进入生产闭包。

## 当前实现与已批准设计

v0.0.1 已发布切片为单 Maven 后端、独立前端工程，按实际业务分包；Chat 包含应用装配、用例、最小 Fake 模型边界和 HTTP 适配。没有 DB、独立 Run 平台、Agent、RAG 或多模块。采用框架成熟 SSE/异步支持，不编写通用并发或网络框架。

v0.0.2 Local Chat 的 F-04/F-05/F-06 已完成，Tag/Release 已发布，尚未部署。它继续使用同一 MVC 应用和同源 UI/API，在内存中增加 Conversation、成功 Turn、最小 Run 和有序 Event；Conversation 保存活动时间、成功历史、当前 Run 与幂等记录。状态由 JDK 内存结构及短临界区保护，TTL 由 Spring 调度和可控 Clock 驱动。F-05 只在应用层增加 Run 到执行任务的短生命周期注册与独立 Cancel 适配，不建设通用调度或进程监管。

执行侧使用固定 worker 池、每会话一个执行槽和零等待队列；SSE 网络发送、等待 Future 与 sleep 不持有业务锁。Run 只有 RUNNING 和 SUCCEEDED/CANCELLED/FAILED 三类唯一终态，成功终态与完整 Turn 原子提交；终态、事件送达和物理 worker 退出是不同事实，容量只能在 worker 实际退出或确定从未启动后归还。浏览器生成会话/Run UUID，使用 fetch/AbortController 和严格 SSE 解析；页面刷新或 New Chat 不恢复旧会话。

本版不引入持久化、Provider SPI、Attempt、Event Store、事件重放、断线恢复、分布式调度或空领域模块。F-05 的 Cancel 先原子竞争终态，再通知已注册执行任务；终态事件仍由该 Run 的唯一流发送路径产生。业务终态后容量不立即归还，只有任务实际退出才释放。F-06 已独立绑定精确 main、构建输入和运行制品完成版本验收，并发布同一已验制品。

## v0.1.0 已发布架构基线（F-07/F-08/F-09 DONE）

v0.1.0 从当前 MVC Chat 契约出发接入一个受控真实 Provider，不建设第二个业务服务或
通用 Provider 平台。Chat 包内只提取应用所需的最小模型调用边界：有序发送增量、
返回明确终态和 usage、关闭当前调用。Fake 与选中的真实 Adapter 共用 ChatService、
Store、执行任务和 SSE 路径；最多合入一个生产 Adapter，Stub 只提供真实 HTTP 协议替身。
框架不拥有历史、Run、预算或最终业务状态。

F-07 已淘汰 Spring AI 2.1.0，确定 Spring WebClient + 显式 Reactor Netty 为唯一生产
技术路径。WebClient 只用于出站调用，不迁移 MVC；生产依赖为 `spring-webflux` 与
`reactor-netty-http`。实现显式禁用 redirect，不添加 retry 算子，并以真实 HTTP Stub
的物理请求计数、socket EOF、帧/累计/事件边界和总 deadline 回归证明合同。

网络 I/O 在业务锁外执行。首个合法终态转换胜出；终态、已送达事件和 transport/worker
实际退出分别建模，只有确认实际退出或从未启动才释放容量。总 deadline 使用单调时间，
连接、首字节或读空闲限制不能替代总时限；取消使用标准客户端能力，不新增锁等待或
无界回调队列。若异步 transport 难以证明实际终止，该候选直接淘汰。

默认启动保持 Fake-only，Stub 只能访问 internal 网络。Live 需要显式模式、受限出站和
单独生命周期；应用不直接加入任意公网，浏览器不能提供 endpoint、模型或凭据。维护者
通过受控只读 secret 注入，Live 进程之外不可读。真实调用前的次数、Token、费用、数据、
网络、deadline、有效期和制品仍须专项批准；进程内预算不能承诺跨重启总预算。F-09 将
唯一 Live 目标固定为 DeepSeek `https://api.deepseek.com/chat/completions`、模型
`deepseek-flash`、thinking disabled；费用按官方高峰期非缓存费率估算，不要求精确
tokenizer 或供应商内部协议开销证明，本地预算不承诺供应商绝对扣费。具体资源、协议、
终态、UI 和验收见 [CHAT](design/CHAT.md)。

Live 出站使用单一 Nginx stream gateway：App 仅位于 internal 网络，静态解析
`api.deepseek.com` 到 gateway；gateway 按 SNI 将固定 `api.deepseek.com:443` TLS
透传到独立出站网络，其他目标失败且不持有凭据。gateway 自身不得解析固定 hostname 到
自身，App 保持端到端 TLS 校验。连接级 gateway 日志与 App 派发前预算计数是两类证据，
不得把 TLS 网络连接数声明为模型 POST 数。

F-08 已在同一 Chat 包内增加 `FAKE/STUB/LIVE` 装配，不扩展业务模型：Fake 默认；
Stub 固定 internal HTTP host 和 dummy key；Live 只从显式 grant/DeepSeek API key 文件
构造，固定 `api.deepseek.com/chat/completions`、`deepseek-flash`、thinking disabled、
最多 4 次物理调用、4096/512 Token、0.10 USD、15 分钟并禁用重定向。runtime grant
同时绑定允许 fixture 与总 deadline；服务端不会接受 grant 之外的 fixture，deadline
必须与运行时配置一致。
预算在每次物理派发前于短锁内保守预留，拒绝不调用下游；known usage 超出预留边界不能
成功。浏览器只从 nonce 获取模式、超时和固定 fixture，不获取 endpoint、模型或 secret。
Stub E2E 经真实 Nginx 覆盖首段、多轮、末尾 usage、SSE keep-alive、取消/transport
退出、物理请求上限和外网隔离。受控 Live 已通过严格 temporary grant 完成真实首段、
多轮、输出中 Stop、容量回收和 App-path 平台记录确认；实际供应商账单金额保持
`UNCONFIRMED`。
F-09 已完成，v0.1.0 Tag/Release 已发布；部署未获授权。Release 不等于部署，也不构成
公网服务、SLA 或多用户隔离承诺。

开发可使用 IDE/前台 Maven 与 Vite 命令（模型相关运行须满足隔离）；受控集成和首版交付优先 Compose + 同源 UI/API（Spring Boot 提供 React 静态资源）。宿主端口只绑定 loopback；容器网络按实际隔离验证。Compose/框架负责生命周期，必要包装保持薄；不继承 Win32/C# 启动器，不自建 PID/锁/进程身份系统。使用独立 Compose 项目和资源名，不操作旧项目。

## v0.2.0 已批准架构合同（第五轮 Rev.1 / v0.2.0 已发布 / F-01–F-13 DONE / REL-01–12 PASS）

保持模块化单体、单应用实例、单 Maven 后端工程及独立前端工程。React/TypeScript 经同源
REST + POST SSE 访问 Spring MVC/Security。Identity 负责账户及认证，Chat 负责会话、
执行、预算和模型调用；Run、Attempt、Budget 是 Chat 内部业务概念，不各自建设通用平台。
JDBC 短事务连接本地 PostgreSQL；现有 ModelClient、Fake/Stub/Live、WebClient/Reactor
Netty、受限 Nginx Gateway 继续复用；Compose 为本地交付方式。

- 认证（D1）：Spring Security 标准 Session 认证；用户名、密码与成熟 PasswordEncoder
  （此前讨论优先 BCrypt，具体实现按标准能力核定）。Session 保存在应用内存，重启后
  重新登录；Cookie 使用 HttpOnly、
  SameSite 并适配实际本地 HTTP 拓扑。保留 loopback、Host/Origin、同源及 CSRF 防护，
  登录失败保护有界。维护者以受控本地命令初始化/创建、禁用账户及重置密码；不建设
  管理后台、JWT、OAuth、SSO、独立认证服务或 Spring Session/Redis。账户禁用或密码
  重置后旧 Session 不得继续获得业务权限；已派发执行按现有取消生命周期安全收尾并保留
  费用记录。
- 账户撤销协调（N2）：禁用与改密由应用层协调器在同一个数据库短事务内完成：Identity
  只更新账户状态、口令哈希与会话版本，Chat 通过自身拥有的 Run 撤销接口处理目标账户
  活动 Run；Identity 不持有 Chat SQL 或 Schema 知识，不使用两个独立提交规避模块边界。
  维护命令入口位于 application 层，不放入 Identity，避免 identity→application→chat→
  identity 包级循环。锁顺序统一为账户记录→活动 Run，Chat 准入与成功提交同样先锁账户
  再锁会话，避免死锁。
- 隔离与数据模型（D2/D3）：每个私有资源操作均根据服务端认证身份验证所有权，客户端
  UUID 只用于定位和幂等，不是授权；跨账户私有资源拒绝。PostgreSQL + Spring JDBC
  （优先标准 JdbcClient/JdbcTemplate）+ Flyway 及数据库约束。六个核心逻辑实体：
  Account（身份、密码哈希、账户状态）、Conversation（所有者、标题、模式、时间）、
  Turn（完整成功 user/assistant 消息对）、Run（请求身份、幂等、业务终态、失败原因）、
  Attempt（可能派发状态、用量、预留及结算）、LiveGrant（授权范围、目标、期限、额度、
  费率）。关系：Account 1:N Conversation，Conversation 1:N Run，Run 0..1 成功 Turn，
  Run 0..1 Attempt，LiveGrant 1:N Attempt。金额用精确十进制数。不持久保存失败输入、
  取消后部分回答、SSE chunk、原始模型响应和完整模型请求日志；删除会话删除聊天正文
  与标题，必要无正文执行记录、幂等标识与费用记录独立保留。
- 执行与幂等（D4/D5）：保留 RUNNING、SUCCEEDED、CANCELLED、FAILED；RUNNING 只能成功
  转换到一个终态，终态不可反转；SUCCEEDED 与完整 Turn 原子提交，CANCELLED/FAILED 不
  提交 Turn。四阶段：T1 接收 Run（认证、所有权、幂等、容量及上下文检查，持久
  RUNNING）；T2 派发准入（再次检查 Run、授权、期限及预算，持久创建唯一 Attempt 并
  预留额度，事务提交成功后才允许 ModelClient.start()）；T3 模型网络执行（不持长事务
  或业务锁，竞争唯一业务终态，成功原子提交完整 Turn）；T4 费用及物理收尾（幂等结算
  或保留未知预留，实际 transport 与 worker 退出后才释放容量）。已接收 Run ID 不得
  再次派发；重复请求可返回冲突，由客户端查询持久结果；旧请求不得隐式重建已删除会话。
  不承诺跨 PostgreSQL/Provider 分布式 exactly-once；禁止隐藏重试、fallback、auth
  refresh 或隐式工具调用。主实例使用单一有界调度观察当前活动 Run 的终态/账户版本，
  发现撤销时复用现有 ChatExecutionTask.cancel 与 transport 关闭；不建每 Run 常驻线程、
  事件总线或额外服务。
- 持久 Live 授权与预算（D6/D7）：唯一真实 Provider 路径沿用
  `https://api.deepseek.com/chat/completions`、`deepseek-flash`、thinking disabled，
  F-12 须核实当前可用性/规格/费率。以一个有效的产品运行授权为主，持久绑定目标、数据
  政策、生效/到期时间、累计调用次数、单次 Token、费用上限及费率、deadline、状态；
  可撤销，异常可冻结。API Key 通过维护者受控只读 secret 文件注入，不保存至数据库、
  浏览器、Git 或 AI 上下文。共享预算：可用额度 = 授权额度 - 已结算费用 - 未释放预留；
  每次真实派发前以数据库短事务原子预留，预算不足拒绝；known usage 按授权费率快照
  估算幂等结算，unknown usage 持续占用保守预留（单次未知费用不必冻结整个 Live，只要
  余额覆盖后续请求且无安全异常）；超预留、额外请求或异常用量冻结 Live 并人工处理；
  重启、会话删除、账户删除、授权续期不得隐式清零累计消费及未知预留。
- 上下文与资源（D8）：持久历史与模型上下文分离；先计入 System Prompt 及当前输入，
  再从最近成功 Turn 向前选择可完整容纳的连续历史，最后按时间顺序发送；不截断单个
  Turn、不自动摘要；失败、取消、部分结果不进入成功上下文。优先复用保守 UTF-8 字节
  估算，不视为精确 tokenizer。明确取消会话空闲 30 分钟自动删除机制：持久会话不因
  空闲、退出登录或重启删除；达到容量上限优先明确拒绝并提示维护，不静默淘汰历史或
  有效幂等记录。
- 恢复与单实例（D10/D11）：启动时先迁移、检查一致性及恢复遗留 Run，再开放 Chat；
  恢复须幂等，不自动重跑、不恢复部分生成、不继续旧后台任务。RUNNING 且无可能派发
  Attempt → FAILED（确定未派发）；RUNNING 且有可能派发 Attempt → FAILED（Provider
  结果未知）；已 SUCCEEDED/CANCELLED/FAILED 保留业务终态；未结算或未知费用保留保守
  预留；终态已提交但未记录 worker 正常退出的遗留 Run 只写明确的恢复标记，保留原终态
  与合法历史，不伪造 worker 退出证据；数据库不可用拒绝新派发；数据不一致或预算异常
  禁止 Live。保持 Compose 单实例，
  验证 PostgreSQL 标准互斥保护（advisory lock 为候选）的适用性；不自建分布式锁、
  leader election、故障接管或进程监管器。Flyway 版本迁移，不修改已发布 migration；
  备份使用 PostgreSQL 标准 pg_dump/pg_restore，备份前停止新 Live 派发并完成执行收尾，
  备份包括账户、会话、历史、Run、Attempt、授权；备份不进 Git、CI 日志或 AI 上下文。
  实际恢复到独立数据库验证登录、历史、隔离、预算及迁移；从备份恢复后旧 Live 授权
  必须冻结或失效，经维护者确认后重新显式授权；正常重启无需重新授权。由受支持的备份
  恢复流程强制执行；不声称数据库能够识别宿主绕过流程的任意磁盘快照回滚。
- 依赖边界：引入 Spring Security、PostgreSQL、Spring JDBC、Flyway、Testcontainers、
  ArchUnit 与一个成熟的 React Markdown 渲染库；不引入 Spring AI、JPA、Redis、MQ、
  WebFlux 服务端架构、通用 Provider SPI、工作流框架或分布式执行系统。依赖具体版本
  须在首次引入前核实兼容性、安全、许可证，不进行无目的全栈升级。

F-10 已合并并交付认证、账户隔离和持久聊天基础。F-11 已合并并在同一模块化单体中增加
`live_grant`、`model_attempt`、T2 派发准入、known/unknown 费用结算、PostgreSQL
session advisory lock、持久实例占用和 guarded recovery；Stub 只使用明确标记的合成
授权，Fake 不消费真实预算，产品 Live 仍关闭。

实例保护分为两层：session advisory lock 只提供正常启动互斥与失锁检测；
`ragent_runtime.instance_occupancy` 单行 bootstrap 元数据保存精确实例 UUID，不随锁连接
断开自动清除。新实例即使取得 advisory lock，也必须先以持锁连接原子登记占用；已有
占用时在 Flyway/恢复前拒绝启动。T1/T2 在短事务内锁定并核对占用 UUID，`chat_run`
持久保存所属实例。正常停止仅在业务准入关闭、执行/transport 退出及 worker 记账确认后
清除自身占用；异常失锁或异常退出保留占用，由维护者确认旧进程和 transport 停止后按
精确 UUID 显式解除。该流程不自动接管旧实例，也不声称 advisory lock 能证明旧进程已退出。

数据库事务提交与 Provider HTTP 发送之间不存在 Provider 支持的原子 fencing。T2 提交后、
发送前若已感知失锁则禁止调用；若失锁尚未被感知且请求可能已发送，则保留 Attempt 和
保守预留，不自动重发。不能把受控测试中的零请求扩大解释为任意瞬时失锁下的绝对
分布式 exactly-once 保证。F-12 已通过 PR #31 合并到 main
`311e00b85c3c5a26ffcf7c12dcea2efee15698ec`，真实 Live 出站仍关闭。

F-12 已随 PR #31 合并，通过 V4、V5 前向 migration 保持 V1/V2/V3 不变：V4 增加 Conversation 模式、PRODUCT
授权政策与唯一 `product-global` budget scope、全局异常门、缓存命中/未命中费率快照、
Attempt cached-token/anomaly 和显式 unknown 处理元数据；V5 增加 `revoked_at`、一致性约束
与不可更新触发器，将 REVOKED Grant 固化为终态。产品 Live 使用数据库 grant key；旧的
grant 文件与进程内预算已移除。不同 PRODUCT Grant 共享累计调用、费用、unknown 与异常
状态，数据库约束禁止第二预算 scope，并限制同一时间仅一个 ACTIVE Grant。
T1 在持久事务中选择完整最近成功 Turn 连续窗口，拒绝上下文模式下错配或单 Turn 截断；
T2 强制 PRODUCT/STUB_SYNTHETIC 环境、数据政策、目标、deadline、Token 上界和费率匹配，
并在全局 PRODUCT 锁下串行聚合预留。Provider 请求以最终 HTTP 序列化字节复核定长窗口；
收到非空 usage 后严格校验缓存、prompt、completion 与 total 一致性，异常保留预留并冻结
全局 PRODUCT 域。备份恢复将遗留 Run 转为不自动派发终态、冻结 PRODUCT Grant 与全局门、
保留 unknown 预留和占用标记。

`SingleInstanceGuard` 内使用一个公平本地读写执行许可关闭实例内竞争：T1、T2 和
`ModelClient.start` 在读取许可内先确认未感知 LOST，再执行各自的最终边界。T1/T2 的读取
许可持续到 Spring 事务模板返回，即覆盖真实提交或提交异常；模型读取许可只覆盖
`ModelClient.start` 启动并返回，不覆盖网络等待、流式读取或 worker 生命周期。确认失锁
立即关闭新许可并发布不可逆 LOST，已获胜的短临界区按原结果完成；正常停止先关闭新许可，
再由写许可等待这些短临界区结束；写许可、worker drain 和最终占用释放共享同一个单调
shutdown deadline。许可未在时限内静默时保持新准入关闭、尽力执行现有取消并保留持久
占用，不强制中断任意 JDBC 或外部 transport。执行许可始终先于状态监视器获取，禁止反向
顺序或读锁升级。因此不会通过持续新请求饿死 LOST 处理。数据库锁顺序
保持为：占用记录 `FOR SHARE`（T1/T2）→ 可选准入
advisory lock（T1）→ 账户记录 → Conversation/Run → Grant → Attempt；T4 收尾不使用
本地执行读取许可，也不依赖新准入。

## v0.3.0 已批准架构合同（第六轮 Rev.1）

保持模块化单体、单应用实例、单 Maven 后端与独立前端工程；Java 21 / Spring MVC /
Security、同源 REST + POST SSE、Compose、本地 PostgreSQL 17 / JDBC / Flyway 全部延续。
新增 `knowledge` 业务包；固定 RAG Workflow 暂在 Chat 内部，不新增 ChatMode。详细行为
合同见 [RAG](design/RAG.md)。

- 领域边界：Knowledge 拥有知识库、原文、文档版本、摄取、Embedding、授权检索与
  Evidence；不反向依赖 Chat，不访问 Chat 内部 Repository。Chat 拥有会话、Run、Attempt、
  预算、生成、成功历史与引用关系。Identity 保留身份/账户职责；application 层协调跨领域
  账户撤权、停止和恢复。未来 Agent 可独立消费 Knowledge，不预建空模块。
- 数据模型：KnowledgeBase（ownerAccountId/name）、Document（knowledgeBaseId/
  activeVersionId）、DocumentVersion（原文/版本/摄取状态/模型身份）、Chunk（versionId/
  原文范围/向量），层级 1:N；Document 持唯一有效版本指针，版本内容不可变。全部 Chunk/
  向量校验后在同一个短事务切换有效版本；失败不产生部分可检索数据，模型调用不在数据库
  锁内。原始字节、元数据与必要规范化文本同存 PostgreSQL，不引入对象存储。
- 固定摄取管线：解析→分块→Embedding→原子激活；上传成功自动启动有界摄取，全局一个
  摄取执行槽、同一文档最多一个进行中候选版本，无无界队列；失败可显式重新发起，重启把
  未完成摄取标记失败、不自动重发。摄取/Embedding 纳入现有实例生命周期（启动恢复、停止
  协调、占用收尾），不能凭 HTTP 取消或 Future 结束声称 Ollama 实际退出。
- 向量检索：候选为 CPU-only Ollama 原生 `/api/embed` + PG17+pgvector + Spring JDBC，
  cosine distance 精确 Top-K，不引入 ANN。绑定模型身份（provider/model identity 或
  digest、维度、输入策略），不同模型向量不可混用；批量返回校验数量、维度、有限数值、
  非零向量与响应边界。固定 internal 服务，禁止任意 endpoint、自动下载/截断/重试与云端
  回退；模型制备与运行隔离并证明真实网络隔离。Fake Embedding 用于确定性测试。
- RAG 执行复用 Chat T1–T4、唯一终态、SSE/Stop、持久预算与单实例保护：T1 准入后先本地
  查询 Embedding、授权向量检索（授权范围进入数据库检索条件），并在原 rank 保留全部
  合法 Top-K Evidence，再构造实际 PreparedRequest 进入 T2 派发准入（实际 Prompt、
  知识权限、有效证据版本、Grant、费用）。不执行词汇覆盖率、固定相似度或二次相关性
  Gate；仅空证据直接拒答且无生成 Attempt。原始问题与实际 Prompt 区分；每轮独立检索，
  不自动把历史回答或证据加入新 Prompt。成功 Turn、结构化引用关系与 Run 成功终态原子
  提交；引用编号由服务端绑定文档/精确版本/Chunk/位置/正文并解析校验，模型不能自造来源。
- 候选部署拓扑：浏览器 → Spring 应用 → PG17+pgvector 与 internal CPU-only Ollama；
  生成沿用现有受限 Gateway → DeepSeek，默认出站关闭。仅新增 pgvector 与 Ollama 两项
  主要基础设施；不新增 Redis/MQ、MinIO/Milvus、通用 Job/Model/Workflow/Vector 平台或
  评测服务。pgvector 与 Ollama 已分别随 F-14/F-15 合并并完成实际准入（见
  [F-14-ADMISSION](F-14-ADMISSION.md)、[F-15-ADMISSION](F-15-ADMISSION.md)）；
  准入项、已实施参数与可用性目标见 [RAG](design/RAG.md)；F-16 继续复用该固定版本与
  digest 的本地 Embedding。

## v0.4.0 已批准架构增量（第七轮 Rev.1 / 方案 B）

保持模块化单体、单应用实例、单 Maven 后端与独立前端工程；Java 21 / Spring MVC /
Security、同源 REST + POST SSE、Compose、本地 PostgreSQL 17+pgvector / JDBC / Flyway、
CPU-only Ollama 固定 Embedding 全部延续。候选检索策略不新增常驻服务/进程、持久化
词法索引、ANN 或 ES。详细行为合同见 [ADVANCED-RAG](design/ADVANCED-RAG.md)。

- 检索边界不变：Knowledge 拥有检索算法，Chat 继续消费 `RagRetriever` / 原始 Evidence；
  不建通用 Pipeline、SearchChannel 插件平台或新评测服务。T1→检索→实际 Prompt→T2→T3→
  T4 流程不变，每轮独立检索、单次查询 Embedding、无额外模型。
- 候选召回与融合（参数未核定）：Dense Top-10/20 + 简单词法或 BM25 Top-10/20（同一
  合法 Chunk 集合、同一分词）→ Chunk 身份去重 → RRF → 最终 Top-5。EXP-07 精确 cosine
  Top-5 为不变对照；零词法匹配时保持 Dense 原序，不把零分全文填满候选。优先
  Java/JDBC 有界扫描，不引入持久化词法索引、异步索引同步或缓存；所有通道及统计在
  SQL 层先限定启用账户、指定库、文档/版本 READY、活动版本及 Embedding 身份。
- 证据组织（条件项）：优先保持 600/800/80 code points、连续原文、既有版本及 Embedding
  输入策略；仅当错误归因为分块或上下文选择时评估 Markdown 标题/段落/FAQ、重叠证据
  消减、文档名辅助及同源排序。跨文档/同文档互补证据和冲突不得因多样性或去重规则丢失；
  保留原始 `documentId/versionId/chunkId/text/offset`，不生成虚拟合并 Chunk。无实证
  不实施。
- 查询理解与 Rerank：规则归一化、显式多问题拆分与非模型重排仅限隔离研究；生成前 LLM
  改写、复杂指代消解、神经 Reranker 和自动意图路由不在本期批准建议内。RRF 与启发式
  重排不是神经精排。
- 资源与费用：PG17.12+pgvector 1.0.0、Ollama 0.40.22、`qwen3-embedding:0.6b` 固定
  digest、1024 维、batch 4、单文档 256 Chunk、账户 2000 Chunk、单文件 64KiB 等 D10
  配额不变；公开 limit 保持 1–5，扩大内部候选池不扩张公开 API。新增 SQL/词法评分受
  剩余时限与取消约束，不重置时钟；无新增 endpoint、自动下载、云端 fallback 或私有
  数据出站。

## 演进约束

- 模块化单体，未来按需建立 identity、conversation、execution、model、chat、files、knowledge、rag、tools、memory、agent、evaluation；此表不是目录清单。禁止循环依赖、跨域写表、访问内部 Repository。实际出现边界再自动验证。
- Knowledge 独立于 RAG/Agent；结构化授权证据供两者复用。固定流程与动态 Agent 并列；模型输出不是权限决定。框架不拥有业务事实、执行状态和审批。
- v0.0.2 的内存会话、Run、事件、幂等、TTL、取消和资源上限按 [CHAT](design/CHAT.md) 执行；本地取消不保证远端停止收费。响应、消息、事件和历史均有界，部分输出和截断不能伪装成功。
- v0.1.0 唯一生产路径为 WebClient + Reactor Netty；Spring AI/落选依赖已清理。旧 Spring AI
  缺 DONE 的负结果、JDK HttpClient 重放及 Flow 并发缺陷只作历史线索；真实模型、网络和
  预算能力不得由依赖选型或设计批准继承。
- v0.2.0 已批准 D1–D11（见上）并按 F-10–F-13 与 REL-01–12 验收执行完毕；F-01–F-13
  DONE、REL-01–12 PASS，v0.2.0 已正式发布（未部署）。优先 PostgreSQL、Spring JDBC、Flyway；
  数据库约束和短事务保护一致性，不在外部调用中持长事务。不修改已发布 migration；
  真实 PG 验证约束/并发。单实例、重启未知结果不盲重发；持久预算保守预留、
  usage/费用未知不当零。
- v0.3.0 Basic RAG 已批准设计（第六轮 Rev.1）：pgvector 与 CPU-only Ollama Qwen3-Embedding-0.6B 已分别随 F-14/F-15 完成实际准入并锁定版本与 digest；先建立精确检索基线，不引入 ANN。文件名不作路径，资源有界，授权过滤必须进入数据库检索条件，并在证据发送至外部模型前完成；版本激活原子；撤权按 D8 定义的派发准入与成功提交事务竞争语义生效；迟到摄取不得复活删除文档；来源可定位。F-16 已实现显式 RAG 会话、引用校验和删除感知历史；F-17 基于 EXP-07 采用全部合法 Top-K Evidence，不设词汇/固定相似度 Gate，仅空证据程序拒答。版本级 RAG-01–12 以实际验收证据为准。

v0.4.0 第七轮设计 Rev.1 已获维护者批准（`ROUND_7_DESIGN_APPROVED`，方案 B）：候选为
有界 BM25 + Dense + RRF，按错误归因选用分块/轻量重排/证据组织；ANN、神经 Rerank、
LLM Rewrite 等不预先承诺纳入，全部候选参数未核定。详细合同见
[ADVANCED-RAG](design/ADVANCED-RAG.md)。

- Agent 工具选择不等于授权；验证完整参数、作用域、次数、费用、时间。审批与完整参数和有效期绑定、一次性消费；未知副作用不重试；恢复重新授权。长期记忆支持隔离、删除和更正。

详细设计随 ROADMAP 进入对应版本才完成。无须在当前版本实现未来约束的代码；任何阶段也不得启用未具备其必要安全边界的功能。
