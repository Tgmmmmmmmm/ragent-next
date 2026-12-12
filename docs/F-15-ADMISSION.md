# F-15 Ollama Embedding 技术准入记录

状态：`IN_PROGRESS / NOT_MERGED / NOT_DEPLOYED`。本记录绑定 F-15 候选分支，最终结果以精确
head 的实际测试、CI 和增量独立审查为准。

## 候选身份

| 项目 | 值 |
|---|---|
| 官方来源 | [ollama/ollama](https://github.com/ollama/ollama) / Docker Hub `ollama/ollama` |
| 运行时镜像 | `ollama/ollama:0.40.22@sha256:d7edb5650ebf7affccf385e66c64dd65c73bb4d49b8d56f9d1250f5873ffcc06` |
| Embedding 模型 | `qwen3-embedding:0.6b` |
| 模型 manifest digest | `ac6da0dfba84a81fdbfbaf330198c33cd77c4cdfc53e8bc50eb581914a15621d` |
| 向量维度 | 1024 |
| 平台 | CPU-only；不声明 GPU/CUDA 设备，Compose 固定 internal 网络 |

模型不由应用自动下载或切换。`scripts/provision-ollama-embedding.ps1` 是显式制备入口，校验
固定模型名和 digest 前缀；应用启动时通过 `/api/tags` 校验运行中模型的完整 digest，只接受
配置中的固定 `/api/embed` 目标和模型身份。摄取与查询共享单槽公平推理许可，容量不足返回
`inference_busy`。

## 实现与验证矩阵

| 检查 | 结果与证据 |
|---|---|
| V7 前向迁移与 Chunk schema | PASS；`KnowledgeMigrationTests`，真实 PostgreSQL 17.12 |
| 固定分块/Unicode 边界 | PASS；`KnowledgeChunkerTests` |
| Fake Embedding 确定性检索 | PASS；`HashKnowledgeEmbeddingClientTests`、Knowledge 集成测试 |
| 自动摄取、失败清理、替换/重试、单候选与重启恢复 | PASS；`KnowledgeIngestionIntegrationTests`、`InstanceOwnershipLifecycleTests` |
| 账户/知识库/effective version 授权 Top-K | PASS；Fake 确定性测试与真实 PG；跨账户返回不存在 |
| 推理容量、撤权与删除竞态 | PASS；共享单槽门、禁用账户在途搜索、迟到激活不复活删除文档 |
| 运行时 ownership/drain | PASS；Knowledge API 全请求持 permit，摄取 worker 同受 guard 控制 |
| Ollama 模型固定身份与 1024 维 | PASS；`RealOllamaAdmissionTests`，模型 `qwen3-embedding:0.6b`，1024 维 |
| 真实中英文检索质量 | PASS；英文 warranty 与中文售后工单均 Top-1 |
| 热查询/冷启动/20 Chunk 延迟 | PASS；676ms / 10,275ms / 14,974ms（目标 3s / 30s / 120s） |
| CPU-only、动态内存与非 OOM | PASS；观测峰值 1.24 GiB；`OOMKilled=false`，无 GPU 设备 |
| Compose internal 网络与外网隔离 | PASS；external egress 不可达，internal Ollama 可达，无宿主端口映射 |
| 取消/超时/实际退出 | PASS；批次 deadline fail-closed；不确定中断保持 `PROCESSING` 并保留实例占用；容器停止实测 |
| V7 实际备份恢复、恢复结构校验 | PASS；恢复结构 `13/13`；行为探针拒绝 no-op/错误列不可变守卫；真实 `pg_dump/pg_restore` 通过 |
| 前端状态/失败重试/基础检索体验 | PASS；lint、Vitest `36/36`、生产构建 |

## 本地门禁

- 首次全量后端：`Tests run: 234, Failures: 0, Errors: 3, Skipped: 3`；其中 2 项为宿主未安装
  `pg_dump`，1 项为新增容量拒绝暴露的旧并发测试排队假设。前者在隔离 test image 中
  `PostgresBackupRestoreTests` PASS，后者已改为逐次等待 Fake 摄取完成，保留 1 MiB 硬断言并
  PASS；最终干净全量以推送后精确 head CI 为准。
- 受影响后端回归：`46/46 PASS, 0 skipped`；覆盖共享推理门、运行时 digest、恢复行为探针、
  V6→V7 数据迁移、Eval 组成、ownership filter、容量拒绝及竞态。
- 真实 Ollama：`1/1 PASS, 0 skipped`；cold/hot/20-Chunk 见上表。
- PostgreSQL 备份安全：8/8 PASS。
- PostgreSQL 恢复故障注入：待最终精确 head 复跑；现有本地证据为 28/28 PASS，合计 36/36。
- Playwright 经实际 Nginx：8/8 PASS。
- 前端：lint PASS、Vitest 36/36、类型检查和生产构建 PASS。

## 风险与边界

- F-15 不实现模型生成、RAG Chat、引用合法性、Evidence Gate 或外部 Provider Live。
- 真实模型质量与延迟只由实际运行结果证明；文档、镜像拉取或单次成功不自动等于 `PASS`。
- 模型名/digest 不一致、响应数量/维度/数值异常、超时、网络不可达均 fail-closed，
  禁止自动重试、截断及云端回退。
- 删除、撤权、重启和延迟摄取不得复活或激活旧候选；相关证据随最终候选补齐。
- 备份恢复不承诺擦除宿主快照、外部副本或既有备份。
