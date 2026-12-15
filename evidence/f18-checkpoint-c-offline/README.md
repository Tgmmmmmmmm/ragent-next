# F-18 Checkpoint C — Selection v1.1 离线执行器准备

状态：`OFFLINE_EXECUTOR_READY_FOR_INDEPENDENT_REVIEW`。真实运行授权为
`NOT_GRANTED`，Selection v1.1 仍为 `DESIGN_CANDIDATE_NOT_FROZEN`。

- Issue：#45
- 基线：`4a5c9e2e5dbe8c986bbaf6adf1518a2b193778e6`
- 实现提交：`4fe95a0e7d2a1bbdabc432458b6211e985c36bf1`
- tree：`e4a93f1dd391e827566c42238d69d46d6af72b54`
- 分支：`f-18/advanced-rag-research-eval`
- 本轮未修改 v1 历史目录、A/B 原始报告或历史勘误；未启动服务，未调用模型，未读取正式
  holdout，未修改生产代码，未启动 F-19。

## Selection v1.1

维护者接受 v1 离线核查中对 `s37` 的边界裁决。v1.1 只把该题改为询问 XQ-77 的“实际
协商功率”，参考答案明确额定上限不能替代实际协商结果，并保留无答案分类、空必需事实及原
可选文档。其他题目和全部 30 篇正文不变。

| 输入 | SHA-256 |
|---|---|
| Dataset v1.1 | `e4390c8c9bb364431ec70f65de29da933cb4c8df428cdeeb8e4f44739d7bdb0a` |
| Manifest | `6e1c774d2f430cbe2aec6e65d2427ee6ba29f5d291960e831ffb2315dfaf6e4c` |
| 执行规则 JSON | `89a478cc30fa153f65e047ee526219cd92dffcc1a773849d725fb42b15a928b3` |
| 规则候选 Markdown | `5b965bf80aab8312c39aae3cd76547ab48112c45db1039cd7aea1776b7854c64` |
| 静态验证明细 | `085ce4bb98afaaf70d9fbb37c428e2068aa8d50e891875ff3c179e82c53609f7` |
| `s37` 裁决记录 | `2afd2774685b3bbf2cd45351e6220820924251e60e43720de962f92b376aa063` |

当前 `KnowledgeChunker` 仍得到 30 文档、46 Chunk；40 问中 32 可答、8 无答案；68 个必需
事实、17 个关键事实、75 个支持区间，理论 Top-5 覆盖保持 32/32。v1 数据集 Hash
`2f5be3a57d0a5e9804086152e6dcccac53ee21cd0753dbebfd444bdd42d26ad1` 和既有验证均保留。

## Checkpoint C 执行器

- `AdvancedRagSelectionStudy` 只承载 Selection v1.1 数据校验和固定纯内存实验；复用
  `KnowledgeChunker`、`AdvancedRagScoring` 与 `AdvancedRagEvaluation`。
- `AdvancedRagSelectionLocalTests` 仅在 `RAGENT_F18_C_ENABLED=true`、
  `RAGENT_F18_C_MODE=REAL_LOCAL` 和显式 Ollama URL 下启用。它沿用 B 的
  `AdvancedRagStudyEmbeddingClient`、`AdvancedRagHttpBudgetProxy` 和生产 Knowledge 服务，
  真实上传 30 篇正文并执行 40 次首次未缓存生产搜索。
- 每个查询在生产搜索前断言缓存未命中，搜索只用一次真实 Embedding；搜索返回后读取同一
  缓存向量供 C-00/01a/01b/02/03 重放，不再嵌入。
- 报告逐题直接记录首次未缓存生产搜索完整耗时，并分别记录 BM25 评分与 RRF 融合的额外
  计算耗时。BM25/RRF 时间明确标为离线候选成本，不冒充生产延迟或 F-19 性能准入。
- `scripts/run-f18-checkpoint-c.ps1` 复用 B 的资源采样、隔离检查、HTTP 预算代理、服务端
  日志解析、三方对账、模型副本隔离和强制清理步骤。Compose 资源上限保持 PostgreSQL
  512 MiB、Ollama 2048 MiB、backend-test 768 MiB，internal 网络、无宿主端口/GPU/
  Live grant、禁下载、无重启。
- 真实证据目录固定为 `evidence/f18-checkpoint-c/`，启动前必须不存在；真实运行结束后由
  脚本一次写入，失败也保留原始环境与报告。

固定矩阵仅含 C-00 Dense Top-5、C-01a/b Dense pool 10/20 诊断、C-02 BM25-only Top-5、
C-03 Dense+BM25 RRF Top-5。晋级比较只对 C-02/C-03 分别相对 C-00 执行既定门槛；Dense
满 32/32 时必须保持 Dense，不采用排序或字符数替代晋级路径。

## 无模型验证

相关 Maven 回归：

```powershell
.\mvnw.cmd -q "-Dtest=AdvancedRagSelectionOfflineTests,AdvancedRagSelectionV11Tests,AdvancedRagSelectionLocalTests,AdvancedRagEmbeddingGuardTests,AdvancedRagResearchTests,KnowledgeChunkerTests,RagRetrievalMetricsTests" test
```

结果：25 tests、24 passed、0 failures、0 errors、1 skipped。跳过项是受环境门禁控制的
`AdvancedRagSelectionLocalTests`，未启动 Spring、PostgreSQL 或 Ollama。

脚本无模型测试：

```powershell
pwsh -NoProfile -File scripts/test-f18-checkpoint-c.ps1
pwsh -NoProfile -File scripts/test-f18-isolation.ps1
pwsh -NoProfile -File scripts/test-f18-reconciliation.ps1
pwsh -NoProfile -File scripts/test-f18-resource-monitor.ps1
pwsh -NoProfile -File scripts/test-f18-cleanup-orchestrator.ps1
```

全部退出码 0。未运行真实 Compose、Docker 服务、HTTP 代理到 Ollama、真实检索选型或
F-19。

## 独立审查与运行

请 Codex B 以全新只读会话审查最终完整 HEAD、真实 Git Diff、Selection v1.1 差异、固定
矩阵、调用/延迟记录和无模型证据。真实运行仍需维护者在独立审查后明确冻结数据集/规则/
执行器 Hash 并单独批准；运行申请见 [real-run-request.json](real-run-request.json)。
