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

## 演进约束

- 模块化单体，未来按需建立 identity、conversation、execution、model、chat、files、knowledge、rag、tools、memory、agent、evaluation；此表不是目录清单。禁止循环依赖、跨域写表、访问内部 Repository。实际出现边界再自动验证。
- Knowledge 独立于 RAG/Agent；结构化授权证据供两者复用。固定流程与动态 Agent 并列；模型输出不是权限决定。框架不拥有业务事实、执行状态和审批。
- v0.0.2 的内存会话、Run、事件、幂等、TTL、取消和资源上限按 [CHAT](design/CHAT.md) 执行；本地取消不保证远端停止收费。响应、消息、事件和历史均有界，部分输出和截断不能伪装成功。
- v0.1.0 唯一生产路径为 WebClient + Reactor Netty；Spring AI/落选依赖已清理。旧 Spring AI
  缺 DONE 的负结果、JDK HttpClient 重放及 Flow 并发缺陷只作历史线索；真实模型、网络和
  预算能力不得由依赖选型或设计批准继承。
- v0.2.0 优先 PostgreSQL、Spring JDBC、Flyway；数据库约束和短事务保护一致性，不在外部调用中持长事务。不修改已发布 migration；真实 PG 验证约束/并发。单实例、重启未知结果不盲重发；持久预算保守预留、usage/费用未知不当零。
- v0.3.0 才引入 pgvector，先精确检索基线；文件名不作路径，限制资源，授权过滤前置于外部模型/精排；版本激活原子、撤权立即生效；来源可定位。v0.4.0 实验后选择混合/精排/ANN 等。
- Agent 工具选择不等于授权；验证完整参数、作用域、次数、费用、时间。审批与完整参数和有效期绑定、一次性消费；未知副作用不重试；恢复重新授权。长期记忆支持隔离、删除和更正。

详细设计随 ROADMAP 进入对应版本才完成。无须在当前版本实现未来约束的代码；任何阶段也不得启用未具备其必要安全边界的功能。
