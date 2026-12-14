# F-18 Checkpoint B — Attempt 1 Failure Record

状态：`FAILED_BEFORE_EMBEDDING`。保留原始 `environment-report.json`、构建日志、控制台日志与
清理日志，不覆盖为后续重跑结果。
现存失败/清理日志的版本化摘录见 [excerpts](excerpts.md)。

- 运行基线：`14be12c9b997956a373d72860dae96b521a8172a`
- 失败阶段：PostgreSQL 启动；测试容器未启动，未发生 `/api/tags` 或 `/api/embed` 请求。
- 根因：新建 PostgreSQL 数据卷上 `cap_drop: ALL` 阻止入口脚本执行
  `chmod/chown`，容器退出码 1。
- 修复：`compose.f18-b.yaml` 仅恢复 PostgreSQL 初始化与降权所需的
  `CHOWN/DAC_OVERRIDE/FOWNER/SETGID/SETUID`；runner 显式清理由自身预建的 Ollama 卷。
- 修复后已用独立诊断项目验证 PostgreSQL healthy、当前用户 `ragent_f18`、
  数据库 `ragent_f18`、`is_superuser=off`、`vector` 扩展存在；诊断项目已清理。
- `environment-report.json` 的 `cleanup=PASS` 记录的是 runner 当次判定；其 Compose
  `down --volumes` 实际跳过了 runner 预建的模型卷，该卷随后已在最终重跑前显式删除。
