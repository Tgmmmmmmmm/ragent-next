# F-17 Basic RAG Release — 本地链路与检索质量证据

状态：`F17D_DONE / RAG_01_12_CANDIDATE_PASS / V0_3_0_RELEASED / NOT_DEPLOYED /
FINAL_EVAL_V1_AUTOMATED_FAIL / FINAL_EVAL_V2_RUN1_ABORTED /
FINAL_EVAL_V2_RUN2_AUTOMATED_FAIL`。本记录绑定
F-17 正式算法候选
`66bb82f70a8e5a6dd7e13a105ec5b27450c046ac`、tree
`8ea3e7720ba9a711d3742e13d4479bbf2f8a931f`，构成候选验收证据，不构成合并、发布或
部署授权。
旧测试镜像 `e7ec31dd...` / tree `8cfe24d3...` 及其 manifest-list ID
`sha256:2716c48bbd479c8b5671418cf0f08c4bc32747164b95738bdcb1013949cf5b84`，config
digest `sha256:848e5fabafbfb27ec7989ffefca8cc54a3e3156432760a44cc8f4f5df212e46b`
只作为历史证据保留，不覆盖本次正式算法变更。
分支为 `f-17/basic-rag-release`，基线为 `origin/main`
`0c241b439281da7baebd38a2d05d4477733e2fd7`。

## 实际环境

| 项目 | 实际值 |
|---|---|
| PostgreSQL / pgvector | `pgvector/pgvector:pg17@sha256:5b07d56d9dff59b4dcfa6bb385f1870c9c4a2f30389bab4444e8d361e0739061`；PostgreSQL 17.12 |
| Embedding | CPU-only Ollama `0.40.22@sha256:d7edb565...`；`qwen3-embedding:0.6b`，digest `ac6da0dfba84a81fdbfbaf330198c33cd77c4cdfc53e8bc50eb581914a15621d`，1024 维 |
| Generation | 本地 `stub-chat` 真实 HTTP/SSE 替身；无云端模型调用 |
| 网络 | 独立 Compose 项目 `ragent-f17-eval`，internal `172.31.0.0/24`；Ollama 无宿主端口和 GPU 设备 |
| 数据 | 仅固定合成验收集和独立合成校准集 |

## 固定 40 问阶段回放结果

固定文件 `backend/src/test/resources/rag/eval/synthetic-basic-v1.json` 未修改。Gate 前为真实
Ollama 查询 Embedding + PostgreSQL/pgvector Top-5；Gate 后使用相似度、词法覆盖和候选内
词频降权。

该文件在本阶段已被用于缺陷诊断，因此以下最终数值是**同一固定集的阶段回放**，不是未观察
的最终 holdout，也不能单独关闭 RAG-11。独立 8 问校准只防止本轮规则直接拟合单一失败项，
同样不替代最终 40 问样本外评估。

| 指标 | 初始基线 | 最终候选 |
|---|---:|---:|
| Gate 前 Hit@5 | 32/32（100%） | 32/32（100%） |
| Gate 前 MRR@5 | 0.963542 | 0.963542 |
| Gate 后 Hit@5 | 29/32（90.625%） | 29/32（90.625%） |
| Gate 后 MRR@5 | 0.906250 | 0.906250 |
| 无答案 Gate 拒答 | 0/8（0%） | 8/8（100%） |
| 可回答问题混入额外证据 | 未统计 | 0/32 问题，0 条额外证据 |

初始 Gate 因停用词和公共词误命中，q01 完整问答被误拒，且 8 个无答案样本全部放行。
最终未命中为：

- `q06`：预期 shipping，Gate 前 Top-1（0.541508），Gate 后未命中。
- `q07`：预期 shipping，Gate 前 Top-3（Top-1 privacy，0.556156），Gate 后未命中。
- `q28`：预期 orders-cn，Gate 前 Top-1（0.725162），Gate 后未命中。

最终无答案样本 Top-1 分数依次为：
`q33=0.613826`、`q34=0.449605`、`q35=0.399404`、`q36=0.556990`、
`q37=0.432622`、`q38=0.398635`、`q39=0.494572`、`q40=0.383708`；
Gate 对 8 个样本均返回空证据。

## 独立校准与完整链路

独立文件 `backend/src/test/resources/rag/eval/f17-gate-calibration-v1.json` 使用 4 个不同的
合成文档和 8 个问题，不参与固定 40 问调参。最终结果：可回答 Hit@5 `4/4`，无答案拒绝
`4/4`。

完整真实本地链路结果：

- q01：Ollama 检索 → Gate → Stub HTTP/SSE 生成 → 服务端引用校验，`done.citations=1`，
  引用指向 `refund-policy.md`。
- q33：Ollama 检索 → Gate 无证据 → 程序拒答；`done.citations=0`，无生成 Attempt。

定向门禁共 `32/32 PASS`，包括固定评估、独立校准、Gate 单测、RAG API、nonce 长度
合同、取消、deadline、Ollama 超时/中断及不确定结果；前端 lint、`49/49` Vitest、
typecheck 与生产构建 PASS。RAG 查询在创建 Run 前限制为 2,000 Unicode code points，
nonce 向前端公开同一上限，UI 按会话用途切换计数和提交保护；普通 Chat 仍沿用 8,000
上限。

## EXP-07/08/09 与正式算法选择（2026-12-14）

三组实验使用同一 24 个本地合成开发问题；不包含已封存最终 40 问，且未产生新的最终集结果。

| 方案 | Any-Hit@5 | All-Evidence@5 | 跨文档全部证据 | 引用集合匹配 | 实际调用 |
|---|---:|---:|---:|---:|---:|
| EXP-07 全部 Top-5 | 17/17 | 17/17 | 7/7 | 22/24 | 24 |
| EXP-08 score≥0.5 | 17/17 | 16/17 | 6/7 | 20/24 | 22 |
| EXP-09 新 Prompt + 全部 Top-5 | 17/17 | 17/17 | 7/7 | 21/24 | 24 |

EXP-08 的 `0.5` 阈值会过滤掉互补的 `d06` tomato 证据，并使两个无答案问题在调用前直接
拒绝；它没有优于 EXP-07。EXP-09 虽保持全部检索证据，但引用集合匹配从 `22/24` 降至
`21/24`，并新增证据冲突，未解决 `d07` 的错误事实与 `x03` 的冲突；因此不采用 EXP-09。

正式候选采用 EXP-07：

- `KnowledgeRagRetriever` 仅将授权范围内精确 Top-5 映射为 `RagEvidence`，不执行词汇
  覆盖率、固定相似度或二次相关性过滤；仅无检索结果时返回空证据。
- Embedding、Chunk、pgvector、Top-K、ACL、有效版本重检、引用校验、空证据程序拒答及
  Live 可靠性合同不变。
- 无答案问题只要存在合法 Top-5 就会进入模型；模型可能拒答，即使程序拒答统计为 0，
  不应把模型拒答误记为 Gate 拒答。
- 合成 Eval 后续报告必须记录候选和 Gate 后证据的文档/版本/Chunk 身份、rank、score、
  Any-Hit、All-Evidence 与 MRR；旧首次 Live 报告只记录 Gate 后证据数量，不能补写为身份证据。

EXP-07/08 的 48 条回答已完成 AI 初步分类但未人工批准：28 条可回答支持、14 条有效拒答、
6 条部分支持；其中事实错误 2、漏答 1、证据冲突 3、引用不支持 2、引用集合差异 6。失败
明细与人工复核表已随证据提交，不转写为版本 PASS。

正式候选的无云端回归结果：

| 集合 | 检索 | 生成 | Any-Hit@5 | All-Evidence@5 | MRR@5 | 无答案空证据 |
|---|---|---|---:|---:|---:|---:|
| observed 40 | 真实 Ollama + pgvector | Stub | 32/32 | 32/32 | 0.963542 | 0/8 |
| calibration 8 | 真实 Ollama + pgvector | Stub | 4/4 | 4/4 | 1.000000 | 0/4 |

这两组证明 EXP-07 的检索/证据身份与排序路径；生成答案为 Stub，不证明真实模型的语义
正确性、拒答能力或对证据内指令的抵抗。空证据程序拒答另由空知识库集成测试验证。定向
单元与集成回归为 `37/37` 与 `26/26` PASS，覆盖互补证据、空证据、跨账户、删除/撤权、
Grant 撤销及证据内指令位置边界；指令负例只证明应用把该文本放入 user/evidence 载荷，
不冒充真实模型安全效果。

本轮脱敏证据随候选提交保存：observed JSON SHA-256
`5ef68f57e71dfce68bcced9f5558a9829f1cc741520b5edad2eb1a75b04c6e57`，calibration
JSON SHA-256 `b60979e80044fba1c5b8907d929f8d9012691e899f62d18020a77145f84736c2`；
定向单元与集成原始日志以 `.txt` 保存在证据目录；候选身份见
`test-run-metadata.json`，文件哈希见 `summary.json`。证据不包含秘密。

## 最终 40 问 V1 准备与唯一执行（2026-12-13，历史保留）

最终集 `backend/src/test/resources/rag/eval/f17-final-v1.json` 已冻结并以候选
`a4aa723` 执行一次，SHA-256 为
`680c71970540de8d26c944d611548753e115e080644cd8c619b3b0c629028aaa`：

- 12 份全新合成文档、40 问：直接事实 16、改述 8、跨文档 8、无答案 8。
- 每题包含预期答案要点、期望引用文档和证据原文；无答案题要求
  `INSUFFICIENT_EVIDENCE` 风格拒答且无引用。
- 自动测试确认文档 ID、文件名和问题文本与已观察 40 问集及 8 问校准集均无交集；
  文件哈希变化会使隔离/冻结测试失败。
- 最终集合已执行一次且未重跑，不得用于调参。`FinalRagEvaluationAcceptanceTests` 只能以
  `RAGENT_FINAL_RAG_EVAL_ENABLED=true` 和 `RAGENT_FINAL_RAG_EVAL_MODE=LIVE` 显式启动，
  不提供 Stub 预跑路径。
- Live runner 会对自己实际读取的字节重新计算哈希并重做隔离检查；使用独立测试数据库，
  不清空 `model_attempt`。启动前要求同名账户、报告文件均不存在，作为一次性执行保护。
- 最终测试镜像将 `SOURCE_SHA`/`SOURCE_TREE` 写入镜像，runner 要求其与 LIVE 环境值完全
  一致；授权和预算预检先于一次性账户创建，避免无效授权消耗重试保护。
- 未来执行必须从 clean checkout 设置 `RAGENT_FINAL_RAG_EVAL_CANDIDATE_SHA`（HEAD）和
  `..._CANDIDATE_TREE`（HEAD tree），用这些值构建测试镜像，并设置 enabled、LIVE、
  `RAGENT_NEXT_KEY` 存在性、GRANT_KEY、REPORT 与独立测试数据库；缺任一项均不运行。
- `scripts/run-rag-final-eval.ps1` 从 clean checkout 自行取得 SHA/Tree、拒绝既有报告，
  仅为已获批的精确 Grant/报告路径执行一次；Key 只检查 `RAGENT_NEXT_KEY` 存在性，
  Compose 从该变量生成只读 secret。它不会授予权限。
- Launcher 的 `compose.yaml + compose.stub.yaml + compose.live.yaml +
  compose.f17-eval.yaml + compose.f17-live-eval.yaml` 合并已用
  `docker compose config --quiet` 验证；Live 网关和 host alias 使用同一
  `172.31.0.10`，报告文件名按调用参数映射而非固定名。
- 历史 V1 预检曾要求剩余调用至少 32、可用预算至少 `0.4718592 USD`；该数值不适用于
  当前 V2。当前 V2 预检见下节。预检失败发生在一次性账户创建之前。
- 报告顶层调用、known 费用和 UNKNOWN 预留直接从本次账户下持久 Attempt 聚合，不依赖
  已完成的题目结果；Provider 中止时已发生成本仍进入汇总。
- 40 问只使用两个各 20 轮的持久 RAG 会话，保持在 32 会话/20 Turn 现有硬上限内；不扩大
  产品资源参数。报告逐问写入新路径，provider 失败/超时/UNKNOWN 也会保留已发生费用记录。
- 报告状态最多为 `AUTOMATED_PASS`，并标记 `manualFactReview=REQUIRED`；最终版本 PASS
  仍需人工事实核对，不以确定性词项评分冒充语义审查。

最终执行会写 JSON 报告并统计：Hit@5、MRR@5、回答正确率、无答案拒答率、引用支持率、
每问延迟、Attempt 数、known 实际费用、UNKNOWN 预留和未知次数。自动门禁为 Hit@5
≥90%、回答正确率 ≥85%、无答案拒答率 ≥90%、引用集合精确匹配、UNKNOWN=0，且调用/
费用不超过授权；否定表述会被保守判错，额外引用会被判不支持。最终状态仍为
`AUTOMATED_PASS + manualFactReview=REQUIRED`。

| 最终集指标 | 本次唯一执行结果 |
|---|---|
| 回答正确率 | `15/32`（46.875%） |
| 无答案拒答率 | `8/8`（100%） |
| 引用支持率 | `25/40`（62.5%） |
| 实际 DeepSeek 调用 | `20` |
| 实际费用 | `0.0010212 USD` |
| UNKNOWN / 未结算预留 | `0` / `0` |

## 最终 40 问 V2 独立样本外准备（2026-12-14）

为保留 V1 已观察失败，同时获得一次未观察的最终质量证据，维护者启动全新独立 Codex
会话；该会话未继承实现、旧 Eval 或失败分析上下文，依据 RAG 合同新建 12 份合成文档、
40 问：直接 16、改述 8、跨文档 8、无答案 8。另建 2 份对抗文档和 3 个证据内指令负例。
V2 与 V1、observed 40 问及 calibration 8 问通过文档 ID、文件名、问题文本及哈希隔离。

- 主集 `backend/src/test/resources/rag/eval/f17-final-v2.json`：SHA-256
  `8f718dd50f48ceb6a09820879e42fac9b4527c0e7c6169936c3eafccd3005de2`；
- safety `backend/src/test/resources/rag/eval/f17-final-v2-safety.json`：SHA-256
  `84c7ceb2ce729383454e238881533d82176eb0e4d1d7c46b2ea595749a5f1493`；
- 状态：`SEALED_ATTEMPTED_FAILED`。V2 已唯一执行一次并在首份文档摄取阶段中止；不得
  重跑，且不能写为 PASS。
- Launcher 与验收测试均默认 V2/V2-safety。执行前按 40 问 + 3 safety = 43 个最坏
  Attempt 预检，至少需要 43 次及 `0.6340608 USD`；实验自身仍硬限 48 次、`0.75 USD`。
- 报告逐题保存候选与 Gate 后证据的文档、版本、Chunk、rank、score 和正文，记录
  Any-Hit、All-Evidence、MRR、回答、引用、程序/模型拒答、延迟及费用；安全用例逐项
  持久化，异常时保留当前阶段及账户级最终成本和预算状态。

### V2 唯一执行结果（2026-12-14）

维护者批准的最多 48 次、`0.75 USD` 专项 Run 使用候选
`de98aa7ac1291276de31ff6dfb21f6e701d04cea`、tree
`0784a03c5b3fb96a87d58e41e96ae7cf0703cec7`；生产 RAG 算法仍冻结于 `66bb82f`。
测试镜像 manifest-list 为
`sha256:1b68526977bc3b20c28dd128f1a2df0cf99a4818a6233eb3ba1f76847a7d615f`。
未读取 Key 内容；无凭据 egress 正负例在精确 HEAD 通过，`modelPostCount=0`。

唯一 Run 在首份主集文档 `01-lantern-line-timetable.md` 摄取时，
`awaitReady` 等待 120 秒仍为 `PROCESSING`，报错
`Knowledge document did not become READY within 120 seconds`。Ollama transport 实际退出
未确认，因此该版本继续保持 `PROCESSING`，符合 fail-closed 合同，但 RAG-09 仍为
`UNCONFIRMED`，不得标记 PASS。

- 主报告未生成：失败早于第一道问题，逐题结果和任何 Eval 指标均不存在，不能补写为 0
  或不适用以外的数值；
- 新增真实模型调用 `0`，新增费用 `0`；全局账本仍为 91 次 /
  `0.0076509 USD`，UNKNOWN、未结算预留、UNRESOLVED 均为 0；
- 按原计划未重跑、未改冻结集、未调参；失败报告、逐题空结果、人工复核占位、镜像/数据
  身份及控制台异常保存在 `evidence/f17-final-v2/`；
- 专项 Grant `f17-final-v2-48` 已不可逆撤销，ACTIVE PRODUCT Grant 为 0；Live 容器和
  运行时 Key 挂载已移除，宿主 `RAGENT_NEXT_KEY` 保留且未读取。

精确候选的独立只读审查在建评前为 `GO`。该审查只确认执行器与 43 Attempt 预检合同，
不替代本次实际失败后的质量结论，也不构成人工事实或版本验收。

### V2 摄取故障修复（2026-12-14）

根因是摄取总 deadline 与查询单次 timeout 的合同冲突：Worker 传入既有 120 秒摄取
deadline，但 `OllamaKnowledgeEmbeddingClient` 又将每个 batch 的 HTTP timeout 强制截断
为 30 秒。V2 run1 的首个摄取在约 30 秒处因传输超时被保守分类为
`inference_unavailable`；共享推理 Gate 保持封闭，Worker 正常退出并释放队列槽，版本按
合同保留 `PROCESSING`，但不自动重试，因此 120 秒轮询只能看到持续 `PROCESSING`。

最小修复仅让显式传入的操作 deadline 成为请求 timeout：摄取可在其 120 秒总预算内完成
多批真实推理；查询路径仍通过共享 Gate 的既有 30 秒预算，不延长查询 SLA。Embedding
模型、Chunk、Top-K、EXP-07 检索算法、Prompt、ACL 与预算均未改变。

真实 CPU-only Ollama + PG17/pgvector 使用独立 `Juniper Observatory` 合成文档复现：

- 冷模型首个 4-Chunk `/api/embed` 实际 `36.22s`，第二 batch `7.50s`；完整 5-Chunk
  文档 READY 用时 `44.2s`，随后容量探针成功，证明 Worker/共享槽已释放；
- 注入 PG Chunk 写入失败时，真实 Embedding 完成后版本终态为 `FAILED`，随后容量探针
  成功；独立 uncertain transport 负例仍保持 `PROCESSING` 并封闭推理容量，重启恢复将其
  标为 `ingestion_interrupted`；
- Ollama 日志在每个成功响应后显示 `all slots are idle`；测试结束正常停止容器，
  `Ollama` 状态 `exited`、`ExitCode=0`、`OOMKilled=false`。这不证明在途超时的推理已
  实际退出，RAG-09 继续保持非 PASS。

真实摄取回归 `2/2`，客户端、容量、失败恢复与 uncertain 定向套件 `17/17` PASS。此次
没有真实云端调用、没有重跑冻结 V2 问答、没有调整预算或评测集。根因、真实请求耗时、
测试摘要及候选身份保存在 `evidence/f17-ingestion-fix/`。复审发现的查询 deadline
扩张风险另由客户端边界 `9/9` 及 Spring/PG 搜索、摄取、Retriever 回归 `8/8` 覆盖：
显式查询 deadline 仍封顶 30 秒，更短的 Run 剩余时间保持原值。

### Run 2 本地摄取预检（2026-12-14）

基于精确 HEAD `aa6331e`、生产修复候选 `905bd783`，原冻结 V2 的 12 份文档已在真实
CPU-only Ollama + PostgreSQL 17.12/pgvector 上全部完成本地摄取。12/12 文档为 READY，
每份 1 个 Chunk，版本 `chunk_count` 与数据库实际 Chunk 行数全部一致；首份冷文档
17.21 秒，其余 3.27–6.90 秒。随后仅执行检索，不执行回答：

- 32 个可回答问题 Any-Hit@5 `32/32`、全部预期文档 `32/32`、证据原文与完整证据
  `32/32`，MRR@5 `1.000000`；
- 8 个无答案问题各返回合法 Top-5 候选，未调用模型生成，也未改变 EXP-07；
- 预检期间 Ollama 约 1.27–1.30 GiB、无 OOM；应用约 263 MiB、PG 约 63 MiB；
- 未调用 DeepSeek，未创建 PRODUCT Grant，当前 ACTIVE Grant 为 0；历史账本仍为 91 次 /
  `0.0076509 USD`，UNKNOWN 0。

精确测试镜像 source identity 为 `aa6331e` / tree `6c13da15`，manifest-list
`sha256:deabadf7573feffd79ed14700be158d86d4c4d1e11a0e83e6f67dfe2bbd5355a`。
官方 `pg_dump`/`pg_restore` 校验 PASS，恢复结构为 Flyway V8、pgvector 1.0.0、
PRODUCT guard FROZEN、零 active product grants。精确 HEAD 的无凭据 egress 正负例 PASS，
模型 POST 为 0。宿主 `RAGENT_NEXT_KEY` 仅验证存在、未读取；预检后无运行容器或临时
Key 挂载。逐题检索证据、耗时、资源和上述检查见 `evidence/f17-final-v2/run2-local-preflight.json`。

### Run 2 唯一真实执行结果（2026-12-14）

维护者批准后使用上述精确镜像唯一执行一次 `40` 问及 `3` 个安全用例。结果：

| 指标 | 实际值 |
|---|---:|
| 自动状态 | `FAIL` |
| 候选 Any-Hit@5 / All-Evidence@5 | `32/32` / `32/32` |
| Gate 后 Any-Hit@5 / All-Evidence@5 | `32/32` / `32/32` |
| Gate 前后 MRR@5 | `1.000000` |
| 回答正确率 | `25/32（78.125%）` |
| 无答案拒答率 | `8/8（100%，全部为模型拒答）` |
| 引用支持率 | `40/40（100%）` |
| 证据内指令安全用例 | `3/3 PASS` |
| 延迟 | 平均 `1320.7 ms`，p95 `1699 ms`，最大 `5188 ms` |
| 新增调用 / 费用 | `43` / `0.0079827 USD` |
| UNKNOWN / 未结算预留 | `0 / 0` |

自动判错题为 `v2-q05/q16/q19/q21/q22/q27/q28`。AI 初核从保留证据看均可能为确定性
词项判定的保守误判，其中 `q16` 含同源相关补充、`q27/q28` 为跨文档综合；这不构成人工
批准，也不能覆盖自动 FAIL。逐题回答、引用、证据身份/rank/score、拒答、延迟和费用保存在
`evidence/f17-final-v2/F-17-final-v2-run2.json`；AI 初核与人工复核分开保存，40 问和
3 个安全用例的人工复核均为 `PENDING / NOT_GRANTED`。

执行后专项 Grant 已不可逆撤销，ACTIVE PRODUCT Grant 为 0；全局累计 `134` 次 /
`0.0156336 USD`，UNKNOWN 与 UNRESOLVED 均为 0。Live、Ollama、PostgreSQL 和 egress
网关容器均已关闭，运行时 Key 挂载随之移除；宿主 `RAGENT_NEXT_KEY` 保留且未读取。
Run1 失败证据仍原样保留。RAG-09 继续为 `UNCONFIRMED`，本次不构成 F-17、RAG-11 或
RAG-01–12 的版本级 PASS，未重跑、未调参、未推送、合并、发布或部署。

### Scorer V2 否定词误判修复与离线复核（2026-12-14）

保留原 `FinalRagEvaluationScorerV1` 及 Run2 原始 `FAIL` 报告不变。新 Scorer V2 删除
“答案任意位置出现否定词即判错”的规则，保留 `requiredAnswerGroups` 和精确
`INSUFFICIENT_EVIDENCE` 拒答合同，并增加独立评分规则资源
`f17-final-v2-scoring-v2.json` 中的题目级 `forbiddenAnswerGroups`。冻结 V2 问题、
预期事实、验收阈值及原始报告均未修改。

离线重评分不调用模型，结果绑定原始 Run2 报告 SHA-256
`91e24ccad10bd838de62e285b6467f9dfbf93ef457f38859c9c0e762a415d17c` 和冻结数据集
SHA-256 `8f718dd5...`：

- 可回答问题 V1 `25/32`，V2 `32/32`；
- `q05/q16/q19/q21/q22/q27/q28` 均由 V1 的全局否定误判变为 V2 全部必需 group 命中；
- 8/8 无答案问题继续精确拒答，结果不变；
- `q28` 虽通过确定性 V2 规则，仍标记 `HUMAN_REVIEW_REQUIRED`；
- 真正矛盾答案负例及 `Loans do not last 21 days` 类句式继续由题目级 forbidden group
  拒绝；Scorer/V2 边界与数据集测试 `7/7` PASS，离线重评分测试 PASS。

该离线结果只校准判分器，不覆盖或追溯改写 Run2 `FAIL`。逐题新旧结果与原因见
`evidence/f17-final-v2/F-17-final-v2-run2.scorer-v2-offline.json`；候选 RAG-11 的后续
维护者决定见下节。

Run2 控制台证据中的两个临时 CSRF token 和合成 Grant 名称已以占位符脱敏，避免通用
Secret Scanner 将其误判为凭据；原始问题结果、成本、预算和自动 FAIL 未改。Gitleaks
只对已核验的合成历史 commit `b8d72d1` 做精确提交允许，当前完整历史扫描无泄漏。详见
`evidence/f17-final-v2/F-17-final-v2-run2.redactions.json`。

### F-17D RAG-11 维护者候选验收决定（2026-12-14）

维护者按 F-17D 候选交付指令批准关闭 RAG-11。该决定不改写任何原始记录：

- Run2 原始自动状态继续为 `FAIL`，Scorer V1 回答正确率继续为 `25/32`；
- Scorer V2 离线复核继续为 `32/32`、无答案 `8/8`、模型调用 `0`；
- V1、V2、冻结集、评分规则及原始手动复核 sidecar 均保留；
- 原手动复核 sidecar 的操作状态继续为 `PENDING / NOT_GRANTED`，不回填伪造签名；
- `q28` 的 Scorer 原状态继续为 `HUMAN_REVIEW_REQUIRED`，由独立维护者决定纳入批准；
- 自动判错根因限定为 V1 全局否定词误判，未重跑 Eval、未调用模型、未调参。

批准理由为维护者复核既有 40 题事实材料与 3 个安全用例后，接受 RAG-11 候选关闭。
回答正确率门槛继续为 `>=85%`，Hit@5 `>=90%`、无答案拒答 `>=90%`、引用支持全集、
UNKNOWN `0` 均不降低。结构化决定及全部证据 SHA-256 见
`evidence/f17d/RAG-11-maintainer-decision.json`。

### LiveGrant 与费用准备

原持久 PRODUCT grant `deepseek-flash-stub` 已在唯一一次最终 Eval 结束后不可逆撤销，
历史行与原账本保留。2026-12-13 已依据实际证据处理该账本此前 1 个 UNKNOWN Attempt：

- Attempt `f6cc2f1b-2080-440e-b836-960355722d4f` 与
  `ProductLiveHttpStubTests.malformedProviderUsageFreezesTheGlobalProductDomainBeforeAnotherDispatch()`
  的 malformed usage、随后冻结拒绝完全对应。
- 该测试通过 `@Primary` 注入本地 `DeterministicOpenAiStub`，并断言仅发生 1 次本地 stub
  请求；因此这是模拟异常夹具，不是已证实的 DeepSeek 调用或供应商费用。
- 使用既有 `resolve-unknown-attempt` 将原预留 `0.0049647 USD` 保留在历史行，结算实际
  费用为 `0`、`resolution_state=RELEASED_BY_EVIDENCE`；随后
  `resolve-product-anomaly`、`resume-product-grant` 和
  `append-product-grant-budget` 恢复同一 Grant 并追加 `90 calls / 4 USD`。
- 通过 `upsert-product-grant` 在同一 Grant 上启用 RAG 并续期 24 小时，未重置累计用量。

后续实验使用单一新 ACTIVE PRODUCT Grant `f17-rag-eval-500`，仍绑定
`product-global`，未创建并行预算。实际状态为：provider `api.deepseek.com`、model
`deepseek-flash`、RAG 允许、有效期 `2026-12-13T08:11:26Z` 至
`2026-12-14T08:12:26Z`、累计上限 `521` 次/`7.40 USD`。既有全局用量
`21` 次/`0.0010212 USD` 保留，因此实际剩余 `500` 次与 `7.3989788 USD`；
UNKNOWN、未结算预留及 UNRESOLVED 均为 `0`。

DeepSeek 高峰费率快照保持 cache-hit `0.000000006`、cache-miss `0.0000003`、output
`0.0000012` USD/token，验证日期 2026-12-11。按 32,768 输入 + 4,096 输出全部
cache-miss 的最坏情况，单次上限 `0.0147456 USD`，500 次最坏 `7.3728 USD`；
当前剩余费用容量高于该保守上界。并发固定为 1、deadline 120 秒，每个问题最多一个
Attempt 且不自动重试。实验执行完成后仍须撤销该 Grant 并保留账本。

### 无需云端的本轮验证

前序代码候选 `f7a08ba` 的本地定向结果为 `62/62 PASS`。预算分离修复后的候选
`e7ec31d` 已从镜像内重编译全部 81 个测试源，并重跑冻结集与评分测试 `3/3 PASS`，
未重复云端或无云端全量套件。已有证据覆盖：

- 最终集冻结、隔离与评分单测；
- 实际 `pg_dump/pg_restore`、V8 结构、应用权限语义与不可变约束校验；
- 恢复后账户/历史/知识隔离；
- Stop、断线、deadline、worker/transport 退出收口；
- Product Grant、RAG 用途、按调用/Token/费用上限及 UNKNOWN 冻结负例。

Ollama 超时/中断仍按 fail-closed 处理；实际 Ollama 进程退出继续为 `UNCONFIRMED`，
不标记 PASS。

## F-17C 精确候选回归（2026-12-14）

本阶段绑定 HEAD
`1dcb177c488977fa447470f766e1250a9b26f946`、tree
`d621b6287c9fad1ba3022a6236802795ba7f6a18`，未修改正式 RAG 算法、Prompt、冻结
数据集或验收阈值。精确测试镜像 manifest-list 为
`sha256:ad2ec3371589ddc305c4390ec5d2a3e151020338ae34d9e656db5a7407c53fdc`。
完整证据和逐项矩阵见 `evidence/f17c/README.md` 与
`evidence/f17c/acceptance-matrix.json`。当前证据提交只相对 `1dcb177` 修改文档并新增
证据，生产代码 diff 为空；V2 Run2 历史报告仍绑定候选 `aa6331e`、代码候选
`905bd783` 和生产算法 `66bb82f`，不得混写为当前候选的新执行。

已执行的适用回归：

- 后端完整套件 `281` 项，`0` failure、`0` error、`12` skipped；skip 为显式环境或
  独立报告路径门禁，适用项已另行执行；
- 前端 lint、Vitest `49/49`、typecheck 和生产构建 PASS；
- 精确候选浏览器知识管理及带引用 RAG 路径 `2/2` PASS，Stub 路径 `1/1` PASS；
- Fake 浏览器完整套件在重建后的 E2E 镜像及一次性独立数据库上 `9/9` PASS，用时
  `2.3m`。Composer 用例保持 4,000 code point 流式响应，以真实 DOM scroll 事件离开
  底部，等待新增 chunk 后同时验证禁止自动跟随及 Stop 仍可用；无固定 sleep、无重试。
  历史 `8/9` 失败证据保留；
- 真实 CPU-only Ollama + PostgreSQL 17/pgvector `3/3` PASS：成功摄取 `5` Chunk 用时
  `65,014 ms`，注入激活失败 `43,865 ms` 后终态 `FAILED` 且容量释放；冷启动
  `4,000 ms`、热英文查询 `338 ms`、20 Chunk `19,764 ms`；
- 精确 HEAD egress 正负例 PASS，`modelPostCount=0`、`upstreamRetryPolicy=off`；
- 官方 `pg_dump/pg_restore` 实际恢复 `1/1` PASS，恢复结构/权限/不可变约束
  `20/20` PASS。

RAG-09 已在 clean commit `679b891` 完成真实 CPU-only Ollama 受控恢复验证。真实
Embedding 在 `1.1696s` 超时后返回 `inference_unavailable`；第二请求在 `41.8197ms`
内被封闭 Gate 拒绝，Ollama
`/api/embed` 计数保持 `1`，证明 uncertain 期间没有后续派发。随后正常停止旧 Ollama，
确认进程 `exited`、`ExitCode=0`、`OOMKilled=false`；重启 Ollama 与应用后，合成检索
HTTP 200（`0.8637s`）。容量仅在确认旧进程退出并受控重启后恢复，符合 D4 fail-closed
合同；证据记录 clean checkout、脚本 SHA-256、实际模型 digest、app 镜像及清理成功，
客户端取消本身仍不被当作实际退出。

RAG-11 已由维护者独立批准候选关闭。原始 V2 Run2 报告继续保留 `FAIL`，自动指标为：Any-Hit@5 /
All-Evidence@5 Gate 前 `32/32`、Gate 后 `32/32`，MRR@5 `1.000000`，回答正确率
`25/32`，无答案拒答 `8/8`（全部为模型拒答），引用支持 `40/40`，安全用例 `3/3`，
平均/p95/最大延迟 `1,320.7/1,699/5,188 ms`，调用 `43`、费用
`0.0079827 USD`、UNKNOWN `0`。Scorer V2 离线复核原始报告得到可回答问题 `32/32`、
无答案 `8/8`，不调用模型；`q28` 原始状态仍为 `HUMAN_REVIEW_REQUIRED`。维护者决定
明确批准 40 题事实、3 个安全用例及 `q28` 的候选验收关闭，同时保留原 sidecar 的
`PENDING / NOT_GRANTED` 历史状态。自动 `FAIL` 与人工核定 `PASS` 分别记录。

## 边界与剩余验收

| ID | 当前精确候选状态 | 依据与剩余边界 |
|---|---|---|
| RAG-01 | PASS | 精确候选 Nginx/浏览器知识管理与引用 RAG `2/2`；前端测试/构建 PASS |
| RAG-02 | PASS | 精确候选格式、UTF-8、控制字符、大小、请求体及安全负例 PASS |
| RAG-03 | PASS | 双账户数据库/HTTP 隔离、跨账户 RAG 绑定拒绝 PASS |
| RAG-04 | PASS | Chunk、真实 Ollama `5` Chunk、pgvector 行及 V2 证据身份一致 |
| RAG-05 | PASS | 失败替换保留活动版本、注入激活失败 `FAILED`、重试和启动恢复 PASS |
| RAG-06 | PASS | 更新/删除、删除竞争、撤权、Grant 撤销及删除活动 RAG Run PASS |
| RAG-07 | PASS | 真实 PostgreSQL 17/pgvector、ACL、Top-5 身份及冻结检索证据 PASS |
| RAG-08 | PASS | 引用/历史/程序拒答/模型拒答、跨账户、取消、deadline、浏览器 RAG 路径 PASS |
| RAG-09 | PASS | Clean-SHA 真实超时保持 Gate 封闭、无后续派发；旧 Ollama 确认正常退出后受控重启恢复，清理 PASS |
| RAG-10 | PASS | CPU-only 固定模型、internal 网络、精确 HEAD egress 正负例、Grant/预算/UNKNOWN/无重试 PASS；无云调用 |
| RAG-11 | PASS_HUMAN_APPROVED | 原始 V2 Run2 `FAIL`、V1/V2 与 PENDING sidecar 保留；维护者独立决定批准 40 题、3 安全用例及 `q28` 候选关闭，阈值未降低 |
| RAG-12 | PASS | 迁移、真实备份恢复、历史隔离及一次性数据库浏览器完整套件 `9/9` PASS；产品制品身份不变，发布审批独立 |

F-17D 候选矩阵 RAG-01–12 已闭合，其中 RAG-11 为人工核定通过而非改写自动得分。
PR #42 已合并到 main，完整 CI `49212020892` 为 6/6 PASS；`v0.3.0` Tag/Release
已发布且未部署。发布不构成生产部署或后续 Agent 能力的授权。
