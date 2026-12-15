# F-18 Checkpoint A — Advanced RAG Offline Research

状态：`OFFLINE_READY`（描述性检查点状态，非 `DONE`，不关闭 F-18 或 ARAG-01 的全部适用要求）。

- Issue：#45
- 基线：`ec883606389fde776b94badf7772dac174334f8c`
- 研究代码提交：`75ffa9fcda6cd217d43376d0e15fb219399cb35b`
- 分支：`f-18/advanced-rag-research-eval`
- 本轮未创建 PR；未读取独立 holdout，未下载或调用模型，未运行 PostgreSQL/Ollama/生成模型或 Live。

## 冻结输入

| 文件 | SHA-256 |
|---|---|
| `f18-advanced-rag-calibration-v1.json` | `1294a28927454bbaa681153e27adf3ef7e477143562dd9d3d3f5fb7e7f6cc4d5` |
| `f18-advanced-rag-offline-rules-v1.json` | `359414674d714de6c1c023e578cd4e415b4b8134036771022fc026078b6af0f8` |

数据为 8 份全新合成文档、24 问（18 可答、6 无答案）；含精确实体/相似型号、中英文改述、
跨文档与同文档互补、长条款、重复/冲突、Unicode 与可替代支持组。Gold 以逻辑文档 ID、
文档正文 SHA-256、Unicode code point 支持区间及事实 ID 冻结；区间引文由测试逐项校验。

复用现有 `KnowledgeChunker(600, 800, 80)` 得到 10 个 Chunk；复用
`RagRetrievalMetrics` 计算文档 Any-Hit/MRR。F-17 EXP-07 仅作对照合同；历史 Run2
报告每问只记录 5 条候选，缺少全库集合与 BM25 的 DF/N/avgdl，不能冒充完整候选池重放。

## 实际命令与结果

相关离线回归：

```powershell
.\mvnw.cmd -q "-Dtest=AdvancedRagResearchTests,KnowledgeChunkerTests,RagRetrievalMetricsTests" test
```

退出码 0：10 tests、0 failures、0 errors、0 skipped。

证据生成：

```powershell
$env:RAGENT_F18_SOURCE_COMMIT='75ffa9fcda6cd217d43376d0e15fb219399cb35b'
$env:RAGENT_F18_COMMAND='.\mvnw.cmd -q -Dtest=AdvancedRagResearchTests test'
$env:RAGENT_F18_EVIDENCE_DIR='H:\workspace\ragent-next\evidence\f18-checkpoint-a'
.\mvnw.cmd -q -Dtest=AdvancedRagResearchTests test
```

退出码 0。生成 [offline-report.json](offline-report.json)（SHA-256
`0071bdfef18595b9d28fc5ef2b51493ce93e327d0e11103f8174d1a51e0372ee`）与
[checkpoint-b-request.json](checkpoint-b-request.json)（SHA-256
`910180edf8cbe848e04a07aebe9c805e8f6f8734ce0043335715c1a2e4687920`）。

## 离线对照

“Dense”是冻结的 signed token-hash cosine 合成夹具，不是 Embedding 模型，也不证明真实语义
收益。文档与查询统一使用英文 `Locale.ROOT` 小写、完整型号/错误码、中文连续汉字单/双字
分词；BM25 使用单库 Chunk 集合的 DF/N/avgdl、正值 IDF、k1=1.2、b=0.75；RRF 名次从 1
起、k=20、权重 1:1；并列按文档 ID 与 code point 区间稳定排序。

| 配置 | 事实覆盖 | All-Evidence | 文档 Any-Hit | 文档 MRR@5 | NDCG@5 | 候选→Top-5 损失 |
|---|---:|---:|---:|---:|---:|---:|
| AR-EXP-00 Dense Top-5 | 27/28 | 17/18 | 18/18 | 0.833333 | 0.831375 | 0 |
| AR-EXP-01 Dense 池 10 | 27/28 | 17/18 | 18/18 | 0.833333 | 0.831375 | 1 |
| AR-EXP-01 Dense 池 20 | 27/28 | 17/18 | 18/18 | 0.833333 | 0.831375 | 1 |
| AR-EXP-02 简单词法 only | 27/28 | 17/18 | 18/18 | 0.972222 | 0.920771 | 0 |
| AR-EXP-02 BM25 only | 28/28 | 18/18 | 18/18 | 0.972222 | 0.955946 | 0 |
| AR-EXP-03 A simple+RRF@10 | 27/28 | 17/18 | 18/18 | 0.916667 | 0.878271 | 1 |
| AR-EXP-03 A simple+RRF@20 | 27/28 | 17/18 | 18/18 | 0.916667 | 0.878271 | 1 |
| AR-EXP-04 B BM25+RRF@10 | 27/28 | 17/18 | 18/18 | 0.944444 | 0.919278 | 1 |
| AR-EXP-04 B BM25+RRF@20 | 27/28 | 17/18 | 18/18 | 0.944444 | 0.919278 | 1 |

唯一失分题为 `q11`（跨文档远程热水说明）：Dense/简单词法缺少事实 `f1`；Dense 池 10/20 与
各混合配置已把该事实带入候选池，但最终 Top-5 丢失，归因为 `candidate_to_context_loss`。
BM25-only 在该合成夹具上完整恢复该事实。6 个无答案题仅单列并记录 `NOT_RUN_NO_MODEL`；
不作为实际拒答结果。

## 风险与未运行项

- 合成 Dense 是机制夹具，不能用来判断真实语义检索收益；以上结果不构成 A/B 产品选型结论。
- 语料仅 10 个 Chunk，且问题/文档为本轮合成校准；不能据此宣称统计显著性或替代独立 holdout。
- 真实本地 Embedding、真实 PG/SQL 权限与统计域、宿主延迟/CPU/RAM/换页、生成语义正确率、
  引用语义支持与真实拒答均为 `NOT_RUN`；没有运行 F-19 或修改生产策略、Chat、迁移、依赖或 CI。
- 历史 F-17 Run2 Top-5 不能还原本轮所需的完整候选池/BM25 统计，未伪补历史候选。

## 检查点 B 申请（未授权）

- 数据：8 份文档、10 个 Chunk；总原文 4,616 code points / 4,876 UTF-8 bytes。
- 物理 `/api/embed` 预算：摄取 8 次（各文档 `ceil(chunkCount/4)` 批）、24 个查询各嵌入一次
  （向量离线复用）、冷/热验证 2 次，总计最多 34 次；无生成、无重试。
- 最大输入内容：6,718 code points / 7,040 UTF-8 bytes（不含协议开销）；单 Chunk 最大
  760 code points，单查询最大 130 code points。
- 时限：单查询 30 秒、单文档摄取 120 秒、整次运行 1200 秒；不重置既有 deadline。
- 模型：已制备的 `qwen3-embedding:0.6b`，固定 digest
  `ac6da0dfba84a81fdbfbaf330198c33cd77c4cdfc53e8bc50eb581914a15621d`，1024 维、batch 4。
- 隔离：独立 Compose 合成校准环境、internal 网络、无宿主端口/GPU、无 Live key 或 grant、
  禁止下载与外部模型出口、单推理槽；模型缺失、隔离/身份失败或请求结果不确定即停止。
