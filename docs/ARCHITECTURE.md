# 渐进架构

首选技术：Java 21、Spring Boot/MVC、Maven Wrapper、React/TypeScript/Vite。具体补丁版本、Node LTS、依赖和镜像在实际引入时核对支持、兼容性、许可与安全，并锁定；不要直接采用旧仓库的版本。模型框架、公共流类型和 HTTP 客户端尚未选定。

## 当前实现与已批准设计

v0.0.1 已发布切片为单 Maven 后端、独立前端工程，按实际业务分包；Chat 包含应用装配、用例、最小 Fake 模型边界和 HTTP 适配。没有 DB、独立 Run 平台、Agent、RAG 或多模块。采用框架成熟 SSE/异步支持，不编写通用并发或网络框架。

v0.0.2 Local Chat 的 F-04/F-05 已合并，F-06 正在独立版本验收。它继续使用同一 MVC 应用和同源 UI/API，在内存中增加 Conversation、成功 Turn、最小 Run 和有序 Event；Conversation 保存活动时间、成功历史、当前 Run 与幂等记录。状态由 JDK 内存结构及短临界区保护，TTL 由 Spring 调度和可控 Clock 驱动。F-05 只在应用层增加 Run 到执行任务的短生命周期注册与独立 Cancel 适配，不建设通用调度或进程监管。

执行侧使用固定 worker 池、每会话一个执行槽和零等待队列；SSE 网络发送、等待 Future 与 sleep 不持有业务锁。Run 只有 RUNNING 和 SUCCEEDED/CANCELLED/FAILED 三类唯一终态，成功终态与完整 Turn 原子提交；终态、事件送达和物理 worker 退出是不同事实，容量只能在 worker 实际退出或确定从未启动后归还。浏览器生成会话/Run UUID，使用 fetch/AbortController 和严格 SSE 解析；页面刷新或 New Chat 不恢复旧会话。

本版不引入持久化、Provider SPI、Attempt、Event Store、事件重放、断线恢复、分布式调度或空领域模块。F-05 的 Cancel 先原子竞争终态，再通知已注册执行任务；终态事件仍由该 Run 的唯一流发送路径产生。业务终态后容量不立即归还，只有任务实际退出才释放。F-06 独立绑定精确 main、构建输入和运行制品进行版本验收，不因 F-05 已合并而自动通过。

开发可使用 IDE/前台 Maven 与 Vite 命令（模型相关运行须满足隔离）；受控集成和首版交付优先 Compose + 同源 UI/API（Spring Boot 提供 React 静态资源）。宿主端口只绑定 loopback；容器网络按实际隔离验证。Compose/框架负责生命周期，必要包装保持薄；不继承 Win32/C# 启动器，不自建 PID/锁/进程身份系统。使用独立 Compose 项目和资源名，不操作旧项目。

## 演进约束

- 模块化单体，未来按需建立 identity、conversation、execution、model、chat、files、knowledge、rag、tools、memory、agent、evaluation；此表不是目录清单。禁止循环依赖、跨域写表、访问内部 Repository。实际出现边界再自动验证。
- Knowledge 独立于 RAG/Agent；结构化授权证据供两者复用。固定流程与动态 Agent 并列；模型输出不是权限决定。框架不拥有业务事实、执行状态和审批。
- v0.0.2 的内存会话、Run、事件、幂等、TTL、取消和资源上限按 [CHAT](design/CHAT.md) 执行；本地取消不保证远端停止收费。响应、消息、事件和历史均有界，部分输出和截断不能伪装成功。
- v0.1.0 根据已有 Chat 契约小型试验 Spring AI、成熟 HTTP/SSE 客户端等。验证真实首段、结束/截断/半流、usage unknown、429/超时/取消、物理请求计数、无隐藏重试和自动工具执行。旧 Spring AI 缺 DONE 的负结果、JDK HttpClient 重放及 Flow 并发缺陷只作历史线索；不锁定未来选择。只维护一个生产 Adapter；不使用 JVM 内部脆弱机制保住选型。
- v0.2.0 优先 PostgreSQL、Spring JDBC、Flyway；数据库约束和短事务保护一致性，不在外部调用中持长事务。不修改已发布 migration；真实 PG 验证约束/并发。单实例、重启未知结果不盲重发；持久预算保守预留、usage/费用未知不当零。
- v0.3.0 才引入 pgvector，先精确检索基线；文件名不作路径，限制资源，授权过滤前置于外部模型/精排；版本激活原子、撤权立即生效；来源可定位。v0.4.0 实验后选择混合/精排/ANN 等。
- Agent 工具选择不等于授权；验证完整参数、作用域、次数、费用、时间。审批与完整参数和有效期绑定、一次性消费；未知副作用不重试；恢复重新授权。长期记忆支持隔离、删除和更正。

详细设计随 ROADMAP 进入对应版本才完成。无须在当前版本实现未来约束的代码；任何阶段也不得启用未具备其必要安全边界的功能。
