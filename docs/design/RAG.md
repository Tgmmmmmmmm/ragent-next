# RAG — 行为合同与验收基线（v0.3.0 Basic RAG 第六轮设计 Rev.1 已批准 / F-14–F-17 NOT_STARTED / RAG-01–12 NOT_RUN）

状态：第六轮设计 Rev.1 已获维护者整体批准（`ROUND_6_DESIGN_APPROVED`）。本文件是
v0.3.0 Basic RAG 的权威合同，记录已批准的产品范围、D1–D10、RAG-01–12 验收、最小技术
准入、候选参数与 F-14–F-17 顺序任务。技术候选尚未通过准入；全部新增验收为 `NOT_RUN`，
任务为 `NOT_STARTED`。RAG 复用 [CHAT](CHAT.md) 的会话、Run、Attempt、预算、生成与
SSE/Stop 生命周期合同；用途 CHAT/RAG 与既有 FAKE/STUB/LIVE 运行模式正交。

## 研究基线

- Next 研究 commit：`dd85adbd0adddb3f307f1bf4dc9dc3a60611f4f3`（v0.2.0 发布基线）。
- Original 研究 commit：`ac855aa2978ffece01c03150b48148b6692a8319`
  （[nageoffer/ragent](https://github.com/nageoffer/ragent)）。
- 原版仅作业务与架构参考：固定摄取内核、知识与问答边界、模型身份和来源编号值得参考，
  不逐文件复刻；无代码复用授权。Next 采用更小的单库事务和所有者权限实现。

## 产品范围

产品方向：**本地知识工程 + 受控云端生成**。登录 → 创建账户私有知识库 → 上传
TXT/Markdown → 自动摄取/向量化 → 文档就绪 → 选择一个知识库问答 → 查看回答与原文引用。

正式范围：

- 知识库创建/查看/重命名/删除。
- 文档上传、列表、状态、原文查看、替换、删除、失败后显式重新发起。
- 严格 UTF-8、固定分块、本地 Embedding、原子激活。
- 授权及有效版本过滤、精确向量检索。
- 显式知识库 RAG、SSE、Stop、历史、拒答、结构化引用与原文定位。
- 可靠执行、恢复、预算及授权。
- 固定中英文合成数据集与最小 Eval。

非目标：PDF、Word、OCR、网页采集、远程同步、知识共享、复杂 RBAC、混合检索、ANN、
问题重写、RRF、Rerank、知识图谱、Agent、MCP、本地生成模型、云端 Embedding、通用
Pipeline、独立 Eval 平台。不重构已经交付的 Reliable Chat，不提前冻结 v0.4.0 及之后
设计。产品定义与取舍的权威位置是 [PRODUCT](../PRODUCT.md)。

## 架构边界

保持 Java 21 / Spring MVC / Security、单 Maven 后端、独立 React/TypeScript 前端、模块化
单体、单应用实例、同源 REST + POST SSE、Compose、本地 PostgreSQL 17 / JDBC / Flyway。
新增 `knowledge` 业务包；固定 RAG Workflow 暂在 Chat 内部。Knowledge 拥有知识库、原文、
文档版本、摄取、Embedding、授权检索、Evidence；不反向依赖 Chat，不访问 Chat 内部
Repository。Chat 拥有会话、Run、Attempt、预算、生成、成功历史与引用关系。Identity 保留
身份/账户职责。现有 application 层协调跨领域账户撤权、停止和恢复。未来 Agent 可独立
消费 Knowledge，但不预建空模块。详见 [ARCHITECTURE](../ARCHITECTURE.md)。

候选部署拓扑：浏览器 → Spring 应用 → PG17+pgvector 与 internal CPU-only Ollama（固定
Embedding）；生成沿用现有受限 Gateway → DeepSeek，默认出站关闭。保留 Fake/Stub/Live、
单实例保护、安全 Markdown、现有网络及请求保护。仅新增 pgvector 与 Ollama 两项主要基础
设施；不新增 Redis/MQ、MinIO/Milvus、通用 Job/Model/Workflow/Vector 平台或评测服务。

## D1 知识权限与数据政策

每个知识库属于一个账户，无共享或权限转让。文档、版本、Chunk、引用均由服务端认证身份和
所有权授权，ID 仅定位。授权范围进入数据库检索条件，不先全库检索再应用层过滤，不自动
扩大知识库范围。

| 数据 | 本期政策 |
|---|---|
| 合成文档 | Fake、Stub、本地真实检索、单独批准的专项 Live |
| 明确授权的非敏感公开资料 | 本地真实检索、按新产品授权进行 Live RAG |
| 非公开私有文档 | 不纳入本期产品范围 |
| 敏感资料、真实敏感业务记录 | 禁止 |

公开资料仍是账户私有资源；所有权与出站许可分开。上传明确数据政策，每次替换版本重新
确认，Live RAG 发起时明确提示问题及检索原文将发送外部 Provider。不能用模型或关键词
过滤替代许可。研发/CI/专项实验只用合成数据，产品与实验授权分离，文档不视为系统指令。

## D2 文件上传与存储

同一 PostgreSQL 保存原始字节、元数据及必要规范化文本，不引入对象存储或文件持久化卷。
优先单文件原始 UTF-8 请求体（文件名作为有界独立元数据），保留现有 128 KiB HTTP 请求体
保护；单文件初始候选 64 KiB。严格 UTF-8、TXT/Markdown 白名单，拒绝非法编码、空文件、
超限和不支持格式。文件名不作路径，拒绝所有 ISO 控制字符（Cc，含 C0/C1）；正文允许
tab/换行/回车。Markdown 不执行 HTML、不自动加载外部资源。现有
ChatRequestBodyLimitFilter 和 Nginx 限制不能被上传入口绕过。

## D3 文档版本与索引

四个主要实体：KnowledgeBase（ownerAccountId/name）、Document（knowledgeBaseId/
activeVersionId）、DocumentVersion（原文/版本/摄取状态/模型身份）、Chunk（versionId/
原文范围/向量）。层级均 1:N，Document 持有唯一有效版本指针；F-14 中 `NULL` 表示尚未
完成 F-15 索引激活，非 `NULL` 必须由数据库约束保证版本属于当前 Document。版本内容不可变。更新准备
新版本时旧版本仍可用；全部 Chunk/向量完成校验后，在同一个短事务提交并切换有效版本。
失败不产生部分可检索数据、不破坏旧版本；模型调用不在数据库锁内。优先有界内存准备完整
结果，必要时按实证复核实现，不预建 staging 平台。

## D4 摄取执行与恢复

固定解析→分块→Embedding→原子激活；上传成功自动启动有界摄取。全局一个摄取执行槽，
同一文档最多一个进行中候选版本；容量不足明确繁忙，无无界队列。失败允许显式重新发起；
重启未完成摄取标记失败，不自动重发。摄取/Embedding 纳入现有实例生命周期，启动恢复及
停止协调；不能凭 HTTP 客户端取消或 Future 结束声称 Ollama 实际退出。无法证明实际退出时
相关容量保持受限并安全收尾，不提前释放实例占用。使用标准执行器能力，不建通用任务平台。

## D5 Embedding 与向量检索

技术候选（准入后锁定版本及 digest）：Ollama CPU-only，Qwen3-Embedding-0.6B 第一候选，
BGE-M3 备选；原生 `/api/embed`，PG17+pgvector，Spring JDBC，cosine distance 精确
Top-K，不引入 ANN。Fake Embedding 用于确定性测试，真实本地 Embedding 用于质量评估及
产品运行。绑定模型身份（provider/model identity 或 digest、维度、输入策略），不同模型
向量不可混用。批量返回校验数量、维度、有限数值、非零向量、响应边界。固定 internal
服务，禁止任意 endpoint、自动下载/截断/重试、云端回退；模型制备与运行隔离，证明真实
网络隔离。

分块采用单一固定策略：优先标题/段落/自然边界，超限按 Unicode code point 安全切分，
保存正文及原文位置；正文与 Embedding 输入关系明确，不重复保存无必要文本。检索限定当前
账户、指定知识库、有效版本，精确 Top-K 后依据实测阈值及上下文预算形成 Evidence。摄取与
查询共用有界推理容量。

## D6 固定 RAG Workflow

用户新建会话显式选择 CHAT/RAG；RAG 会话固定绑定一个知识库。用途 CHAT/RAG 与既有
FAKE/STUB/LIVE 运行模式正交，不新增 ChatMode。

T1 Run 准入（身份、会话、幂等、容量）→ 本地查询 Embedding → 授权向量检索 → Evidence
Gate（相关度及证据预算）→ 构造实际 PreparedRequest → T2 派发准入（实际 Prompt、知识
权限、有效证据版本、Grant、费用）→ T3 现有生成与 SSE/Stop/唯一业务终态 → T4 费用及
实际退出收尾。Gate 不通过直接拒答，无生成 Attempt。原始问题与实际模型 Prompt 区分，
避免污染历史、标题及幂等。全流程共用总 deadline，不重置生成时限。每轮独立检索，不自动
将此前回答或证据加入新 Prompt，不承诺省略主语的上下文追问。

## D7 引用与拒答

服务端为每次检索建立有限证据编号，绑定文档 ID、精确版本 ID、Chunk ID、原文位置和证据
正文；模型只能引用提供的编号，服务端解析校验，不接受模型自造来源 URL/身份。编号一致
贯穿 Prompt、SSE、历史和 UI。成功 Turn、结构化引用关系、Run 成功终态原子提交；非法
引用不能成为正式成功回答，临时 SSE 内容不等于已验证。无有效证据或低相关度时程序拒答；
有候选证据但不能支持结论时模型拒答。无证据拒答是合法成功结果，可不创建生成 Attempt。
检索异常、超时、撤权不能伪装为拒答。引用编号合法并不等于语义支持，需 Eval 验证。

## D8 更新、删除、撤权与历史

更新成功后新问答只检索新版本，失败保留旧版本。历史引用可定位保留旧版本，标明历史版本。
删除文档删除原文、版本、Chunk、向量；删除知识库删除所属知识并禁止继续问答。删除后历史
引用显示来源已删除，不开放旧原文。历史回答正文不自动改写，也不用于新 RAG 证据。保留的
历史版本计入配额；失败摄取清除不需要的候选正文及索引。删除不承诺擦除旧备份或已复制
内容。

禁用账户阻止新访问、激活、派发和成功提交。删除/撤权/更新与激活、T2、成功提交有明确
事务竞争语义：撤权先于派发准入提交则拒绝；派发准入先于撤权则按可能已派发处理并取消、
有界收尾；撤权先于成功提交则不得成功。已发送内容或已显示 SSE 不能保证撤回；不在数据库
锁内执行网络调用。迟到摄取不得复活删除文档。

## D9 Live 授权与费用

保留 Run→0..1 Attempt，复用既有 DeepSeek、Gateway、T1–T4、LiveGrant、UNKNOWN、冻结、
预留及不可逆撤销语义。不建 Embedding 第三方费用账本；本地推理仍有资源成本和执行约束。

V4 单一 ACTIVE 产品 Grant 与 V5 不可逆撤销保持。为现有单一有效产品 Grant 增加明确 RAG
用途授权，继续共用 `product-global` 费用范围，不引入并行预算。旧授权默认不允许 RAG，
不修改已撤销 Grant 扩张权限。新授权必须明确 RAG 及数据政策；实际 Prompt（System Prompt、
问题、证据、协议开销）共同计入保守预算。保留旧 UNKNOWN 与费用状态。专项研发 Live 单独
批准，仅合成数据，不借产品授权。设计/文档批准不等于开启 Live。

## D10 资源边界

| 参数 | 已批准值 |
|---|---:|
| 单账户知识库 | 10 |
| 单账户文档 | 100 |
| 单文档版本 | 10 |
| 全局知识库 | 1,000 |
| 全局文档 | 10,000 |
| 全局版本 | 50,000 |
| 全局原文总量（含历史版本） | 256 MiB |
| 单文件 | 64 KiB |
| 单账户原文总量（含历史版本） | 1 MiB |
| 单账户 Chunk 总量 | 2,000 |
| 单文档 Chunk 上限 | 256 |
| Chunk 目标长度 | 600 code points |
| Chunk 最大长度 | 800 code points |
| Overlap | 80 code points |
| Embedding 维度 | 1024 |
| Embedding 批量 | 4 |
| 摄取并发 | 1 |
| Embedding 推理并发 | 1 |
| Top-K | 5 |
| Live Run 总 deadline | 优先保持现有 120 秒 |

上述知识库/文档/版本数量与账户/全局原文总量是 F-14 硬上限；Chunk/Embedding/Top-K
等 F-15 参数仍为候选，待实测核定。F-14 的 create/upload 在同一数据库事务内获取
`pg_advisory_xact_lock`，完成账户/全局计数、校验和写入，并发请求不得突破上限；删除只
减少资源，不新增配额路径。现有 Chat 已批准参数不随意扩大，不以低资源环境降低安全合同。

## 最小技术准入

pgvector：PG17 兼容、现有数据卷迁移兼容性、V1–V5 前向迁移、扩展安装权限、JDBC 向量
参数与查询/事务、pg_dump/pg_restore 实际恢复、镜像/许可/安全/版本锁定。不顺便升级 PG
大版本。

Ollama：CPU-only 加载、固定模型身份和 digest、向量数量及维度、真实中英文检索质量、
内存/换页/OOM、与现有 Compose 共存、取消/实际退出与容量、外网隔离。候选可用性目标：
热模型单问题 ≤3 秒；冷启动并完成单问题 ≤30 秒；20 个典型 Chunk 摄取 ≤120 秒。非实测、
非预先 PASS。优先串行验证，模型下载和运行隔离，不擅改宿主环境。候选失败定位根因，同类
重大问题两轮未解决复核设计；不得自行转向云端 Embedding 或本地生成。只在必要时研究备选
模型。

宿主环境（交接记录）：i5-6200U（2C/4T）、16 GB RAM（报告时可用约 3.39 GB）、AMD
Radeon R5 M330 2 GB / Intel HD 520、Windows 10 Pro 22H2 x64、无 NVIDIA/CUDA。硬件
性能未实测，不以此声称准入 PASS。

## 最小 Eval

固定合成中英文手册/FAQ（建议 10–15 份，40 问）：直接事实 16、同义改述/中英文检索 8、
跨段落/易混淆事实 8、无答案/证据不足 8。记录预期事实、正确来源和支持原文位置。少量
校准题与最终评估题分开。候选目标：Hit@5 ≥90%、回答正确率 ≥85%、无答案拒答率 ≥90%；
在准入阶段核定，不宣称达标。记录 Recall@5、MRR@5、引用支持率、延迟及实际调用/估算
费用/UNKNOWN；报告分子、分母及失败案例。安全及数据完整性采用确定性硬门禁，不由平均
质量分抵消。固定 JSON、现有测试和人工事实核对即可，不引入 RAGAS/LLM Judge 平台。

## 验收合同（全部 NOT_RUN）

| ID | 验收 |
|---|---|
| RAG-01 | 知识库及文档管理、真实浏览器链路 |
| RAG-02 | 文件格式、编码、大小及安全边界 |
| RAG-03 | 双账户知识、检索、引用隔离 |
| RAG-04 | 分块、原文定位、真实 Embedding |
| RAG-05 | 原子激活、失败清理、版本完整性 |
| RAG-06 | 更新删除、账户撤权、执行竞争 |
| RAG-07 | 真实 pgvector 授权精确检索 |
| RAG-08 | RAG 问答、引用、拒答、历史 |
| RAG-09 | Stop、断开、恢复、实际资源退出 |
| RAG-10 | 模型隔离、出站授权、费用合同 |
| RAG-11 | 固定 Eval 与真实性能结果 |
| RAG-12 | 迁移、备份恢复、历史回归及正式制品 |

安全/权限/费用/并发/数据完整性及正式版本验收独立只读审查；测试必须证明攻击前置及竞争
条件真实成立。未执行不得记 PASS，旧 SHA 证据不能证明新候选。适用历史 Chat 合同继续
有效。

## 顺序任务（全部 NOT_STARTED）

- F-14 Knowledge Foundation：pgvector 准入、Knowledge 数据模型、知识库、文件上传/原文
  查看及权限隔离；交付用户管理文档能力。
- F-15 Ingestion & Retrieval：Ollama 准入、分块、真实 Embedding、原子激活、更新删除、
  授权检索与恢复；交付真实语义检索。开始固定 Eval 数据集。
- F-16 Grounded RAG Chat：RAG 会话、固定 Workflow、引用拒答、执行生命周期、产品授权、
  前端体验及回答质量验证；交付完整证据问答。
- F-17 Basic RAG Release：完整 RAG-01–12、固定 Eval、适用历史回归、实际备份恢复、专项
  Live、独立审查、精确候选及正式制品。

每个实施任务一个 Issue、一个任务分支、一个聚焦 PR，按风险独立审查；普通问题由 Codex
实施/审查闭环。局部测试优先、候选完整适用门禁。技术准入嵌入实际任务，不额外建设平台。
合并、发布、部署、真实外部模型调用各自授权。文档同步不授权 F-14、Git 写入、依赖/模型
下载、代码修改、真实模型调用、合并、发布或部署。
