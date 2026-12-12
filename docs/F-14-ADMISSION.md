# F-14 pgvector 技术准入记录

状态：`MERGED_MAIN / NOT_DEPLOYED`。PR #35 已 squash 合并为 main
`546a2b983936c0dcc1bb73f4a168412a5a605c21`；源分支 `feat/f14-knowledge-foundation`
保留在 `10b8f67` 供回退。本记录不代表发布或部署。

## 候选身份

| 项目 | 值 |
|---|---|
| 官方来源 | [pgvector/pgvector](https://github.com/pgvector/pgvector) |
| 镜像 | `pgvector/pgvector:pg17@sha256:5b07d56d9dff59b4dcfa6bb385f1870c9c4a2f30389bab4444e8d361e0739061` |
| PostgreSQL | 17.12（Debian 17.12-1.pgdg13+1） |
| pgvector | 1.0.0 |
| 平台 | linux/amd64（本任务与 GitHub Actions 实际执行平台） |
| 许可证 | PostgreSQL License（官方仓库 `LICENSE`） |

固定 digest 已同时写入 `compose.yaml`、CI PostgreSQL service 与
`PostgresTestSupport`；不使用 `latest`。仅新增 PostgreSQL 内扩展，不增加宿主软件、GPU/CUDA
依赖或独立向量服务。

## 已验证事项

| 检查 | 结果与证据 |
|---|---|
| 现有 V5 数据卷在 pgvector 镜像上启动 | PASS；`ragent-next_postgres-data` 原有 V5 schema 正常启动 |
| 应用启动时 V5→V6 前向迁移 | PASS；应用健康，`flyway_schema_history` 最新成功版本为 `6` |
| 既有数据保留 | PASS；迁移后该卷仍有 2 个账户、7 个会话，新增 Knowledge 表为空 |
| 全新数据库 V1–V5→V6 迁移 | PASS；`KnowledgeMigrationTests`；V6 前无 Knowledge 表/扩展，V6 后为版本 6 |
| 扩展安装权限 | PASS；迁移用户可执行 `create extension if not exists vector` |
| JDBC 与真实 PostgreSQL 事务 | PASS；Knowledge 集成测试、事务回滚测试与精确 CI 的 205 项后端测试 |
| 资源硬上限 | PASS；账户 10 知识库/100 文档，全局 1,000/10,000/50,000 版本，账户 1 MiB/全局 256 MiB 原文 |
| 并发资源边界 | PASS；事务级 `pg_advisory_xact_lock`，账户/全局知识库上限与并发上传均有确定性测试 |
| 文件元数据 | PASS；文件名拒绝全部 ISO 控制字符（Cc），合法 Unicode 文件名可用 |
| 版本指针完整性 | PASS；F-14 上传保留 NULL，非 NULL 由组合外键保证属于当前 Document，跨文档引用提交失败；内容查看使用最新已上传版本 |
| pgvector 类型与距离算子 | PASS；`vector_dims('[1,2,3]')=3`、L2 距离、cosine 距离测试通过 |
| Compose 与现有应用/代理共存 | PASS；pgvector PostgreSQL、Spring 应用、Nginx 代理全部健康 |
| 真实备份与恢复 | PASS；`PostgresBackupRestoreTests` 恢复 Knowledge 原文并验证双账户隔离 |
| 维护脚本备份安全 | PASS；8/8 |
| 维护脚本恢复与负例安全 | PASS；28/28（含 V4/V3 拒绝、V6 结构校验、撤权防护） |
| 真实浏览器链路 | PASS；Playwright 经 Nginx 完成知识库、上传、状态、原文与删除 |

## 执行摘要

- `KnowledgeMigrationTests`：V5 目标迁移后最新版本 `5`，随后升级到 `6`，扩展版本非空。
- 精确候选 CI `48994915312`：5/5 SUCCESS，绑定 `9609d83`；后端
  `Tests run: 205, Failures: 0, Errors: 0, Skipped: 2`。跳过的 2 项是未注入
  `RAGENT_CANARY_URL` 时按环境条件跳过的 `NetworkIsolationTests`；Compose 的
  Fake/Stub E2E 与 PostgreSQL 维护隔离门禁实际通过，不能把这两项计为本地 JVM PASS。
- 前端：lint PASS、Vitest `35 passed`、生产构建 PASS。
- 维护备份套件：`SUMMARY pass=8 fail=0`。
- 维护恢复套件：`SUMMARY pass=28 fail=0`。
- Playwright：`8 passed`，其中 Knowledge 场景经真实 Nginx 与 PostgreSQL。

## 未完成与风险

- 未部署到生产，也未执行 F-15 的 Ollama、Embedding、索引或检索准入。
- RAG-01–03 的版本级验收仍为 `NOT_RUN`，不能把本记录的局部证据扩大为正式发布证据。
- 本 Windows 宿主无法由 Testcontainers 访问 Docker Desktop 命名管道，因此本机验证使用一次性
  pgvector 容器/Compose PostgreSQL；CI 使用固定 digest 的 service。
- 未创建 ANN 索引；F-14 不包含向量索引、Top-K 或 RAG Workflow。
- 备份恢复不承诺擦除宿主快照、外部副本或既有备份中的历史内容。
