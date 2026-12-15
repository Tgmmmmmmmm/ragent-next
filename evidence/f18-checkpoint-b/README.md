# F-18 Checkpoint B — Real Local Dense & Evaluation

原始执行状态：`REAL_LOCAL_COMPLETED`；结合勘误的历史 B 状态为
`REAL_LOCAL_COMPLETED_WITH_ERRATA`，独立服务端对账仍 `NOT_VERIFIED`；F-18 仍为
`IN_PROGRESS`，不提前关闭。
采样、服务端对账与镜像清理措辞的后续勘误见 [ERRATA](ERRATA.md)；原始 JSON 不改。

- Issue：#45
- 分支：`f-18/advanced-rag-research-eval`
- 运行代码提交：`f35d18e13d6ee2214e06989a9ecc32f96e044a6c`
- tree：`57feeb2e1ae18f93ba499eff497ccfd97e2f868b`
- A 证据：`evidence/f18-checkpoint-a/` 保持原样。
- 首败保留：`evidence/f18-checkpoint-b-attempt1-failed/`（PostgreSQL 初始化权限根因；未发生
  `/api/tags` 或 `/api/embed`）。

## 固定输入与执行

- Dataset SHA-256：`1294a28927454bbaa681153e27adf3ef7e477143562dd9d3d3f5fb7e7f6cc4d5`
- Rules SHA-256：`359414674d714de6c1c023e578cd4e415b4b8134036771022fc026078b6af0f8`
- 8 份合成文档、10 个 Chunk、24 问（18 可答 / 6 无答案）。
- 模型：`qwen3-embedding:0.6b`，digest
  `ac6da0dfba84a81fdbfbaf330198c33cd77c4cdfc53e8bc50eb581914a15621d`，1024 维，batch 4。
- 独立数据库 `ragent_f18`，非超级用户角色 `ragent_f18`，真实 PostgreSQL 17.12 / pgvector，
  Flyway 既有 V1–V8 全部应用成功。
- 真实运行命令：`pwsh -NoProfile -File scripts/run-f18-checkpoint-b.ps1`（attempt 2），退出码 0。
- 精简测试证据：[local-embedding-report.json](local-embedding-report.json)（SHA-256
  `3a46b66a8a404f0e2b8b37c002f82b3ba42c2293ff8482c2f16e5e23c0a30c88`）；
  环境报告：[environment-report.json](environment-report.json)（SHA-256
  `74121a8e293663fe1404f2055fe3693e8ddcb37b0e62e0fca296fb6eb61d0d5a`）。

## 调用与身份对账

- `/api/tags`：1 次，成功；先于任何 Embedding。
- `/api/embed`：34 次尝试、34 次转发、0 次拒绝；恰好等于摄取 8 + 查询 24 + 冷热探针 2。
- 查询：24 个唯一问题各物理嵌入一次；24 次生产搜索调用全部命中查询向量缓存。
- 无隐式重试；注入错误/超时由 Fake 测试验证先计数且不重发。
- 预算边界位于 `backend-test` 进程内的 HTTP 边界，发送前计数；不增加 Compose proxy 服务。

## 真实检索结果

“Dense”为真实本地 Ollama 向量；“Simple/BM25/RRF”为固定参数的离线重排。所有配置的
文档 Any-Hit 均为 18/18，候选池到最终 Top-5 的事实损失为 0。

| 配置 | 事实覆盖 | All-Evidence | 文档 MRR@5 | NDCG@5 |
|---|---:|---:|---:|---:|
| AR-EXP-00 Dense Top-5 | 28/28 | 18/18 | 0.972222 | 0.954835 |
| AR-EXP-01 Dense 池 10/20 | 28/28 | 18/18 | 0.972222 | 0.954835 |
| AR-EXP-02 简单词法 only | 27/28 | 17/18 | 0.972222 | 0.920771 |
| AR-EXP-02 BM25 only | 28/28 | 18/18 | 0.972222 | 0.955946 |
| AR-EXP-03 A simple+RRF | 28/28 | 18/18 | 0.972222 | 0.938409 |
| AR-EXP-04 B BM25+RRF | 28/28 | 18/18 | 1.000000 | 0.979799 |

- Simple-only 仅漏 `q11/f1`（`candidate_miss`）；BM25-only、A、B 均恢复 `28/28`。
- `q11`：生产 Dense Top-5 第 1、2 名分别为 `pilos-home-plus-manual` 与
  `pilos-home-manual-zh`，覆盖 `f2`、`f1`；BM25+RRF 保持两者在前两名。
- Hybrid 原始候选条目为 13–20，唯一 Chunk 为 10；Dense 为 5/10。原始与唯一口径均写入
  逐题记录。
- 语料只有 10 个 Chunk，Top-10/20 候选深度均覆盖完整合法集合，故深度比较标记
  `NOT_INFORMATIVE`，不据此宣称收益。

## 延迟与资源

- 冷探针：`15,918 ms`；热探针：`1,466 ms`。
- 24 个查询嵌入：p50 `1,000 ms`、p95 `2,412 ms`。
- 容器内存上限：PostgreSQL 512 MiB、Ollama 2048 MiB、backend-test 768 MiB；
  `memswap_limit` 同值，无宿主端口、无 GPU、无 Live key/grant；网络 `internal=true`。
- 宿主最低可用 RAM：`3,584,065,536` bytes；Docker 最低可用：`1,810,506,973` bytes；
  pagefile 峰值：`1,800 MiB`；无 OOM、无资源中止、无换页中止。
- 运行结束后 `ragent-f18-b` 容器、网络、PostgreSQL 卷与本次模型副本卷均已清理。

## 风险、未运行项与 F-19 建议

- 仅校准集，未读取独立 holdout；未运行生成模型、未访问外部模型、未下载模型、未启动 F-19。
- Dense 基线在事实覆盖上已经饱和（18/18 All-Evidence）。B 只在 `q14`、`q15` 的排序指标
  上有小幅提升，不能据此宣称语义答案或产品收益，也不满足“独立 holdout 至少恢复两道
  未完整覆盖题”的量表。
- 按 AR-D9，基线已饱和时须在打开 holdout 前由维护者批准**预注册等效收益标准**。
  建议 F-19 暂不启动；若继续，仅以 **B（BM25+RRF）**作为主候选、BM25-only 作为最小
  对照，在独立 holdout 上以相同覆盖下的排序/上下文效率与复杂度作冻结对照。若未达到
  预注册等效收益，保持现有 Dense 并暂停或退回，不冻结生产参数。
