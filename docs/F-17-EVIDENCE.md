# F-17 Basic RAG Release — 本地链路与检索质量证据

状态：`LOCAL_CANDIDATE_EVIDENCE / NOT_RELEASED`。本记录绑定 F-17 代码候选
`19855f2`，不构成合并、版本验收、发布或部署结论。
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

## 边界与剩余验收

| ID | F-17 阶段可用证据 | 剩余验收 |
|---|---|---|
| RAG-01 | F-14 真实 Nginx/浏览器知识库与文档管理；F-16 历史 SHA 的浏览器 E2E | 精确最终候选的完整浏览器回归 |
| RAG-02 | F-14/F-15 格式、UTF-8、大小、控制字符和请求边界局部测试 | 最终候选完整安全负例套件 |
| RAG-03 | F-14–F-16 双账户知识、检索、引用隔离局部证据 | 最终候选双账户全链路复核 |
| RAG-04 | F-15 固定分块与真实 Embedding；本次 10 文档真实摄取和引用位置 | 最终候选分块/定位完整回归 |
| RAG-05 | F-15 原子激活、失败清理、版本完整性历史证据 | 精确最终候选复核 |
| RAG-06 | F-15 更新删除/撤权竞争；F-16 删除取消活动 RAG Run | 最终候选并发竞争全套复核 |
| RAG-07 | 本次真实 PG17+pgvector、账户授权 Top-5、40 问检索 | 最终候选 ACL 完整回归 |
| RAG-08 | F-16 Workflow；本次真实本地可回答与无答案链路 | 最终候选历史/引用/拒答全套复核 |
| RAG-09 | 本次取消、deadline 和 Ollama 中断测试 | 真实 Ollama 实际退出未确认；继续保持 fail-closed 和容量占用 |
| RAG-10 | F-15 CPU-only、固定 digest、internal 网络；F-16 Grant 合同 | 专项 Live RAG `NOT_RUN`，未获授权 |
| RAG-11 | 固定 40 问阶段回放达到检索候选目标；独立 8 问校准通过 | Gate 冻结后的未观察 40 问最终评估、回答正确率、语义引用支持率、延迟及费用仍待真实生成评估 |
| RAG-12 | F-14/F-15 历史备份恢复；本次 V8 迁移启动 | 最终候选实际备份恢复、历史回归、完整制品和制品身份 |

RAG-01–RAG-12 均不因本记录获得版本级 PASS；固定 40 问的阶段回放也不构成 RAG-11
最终样本外证据。专项 Live、适用历史回归、实际备份恢复、正式制品、独立只读审查及
发布审批仍属于 F-17 后续阶段。
