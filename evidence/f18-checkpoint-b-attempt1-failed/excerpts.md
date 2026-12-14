# Attempt 1 现存失败与清理日志摘录

以下为现存未版本化日志的必要脱敏摘录，未改写；原始
[environment-report.json](environment-report.json) 保留原样。

`cleanup.log` 原文摘录：

```text
 Container ragent-f18-b-ollama-1 Stopping
 Container ragent-f18-b-postgres-1 Stopping
 Container ragent-f18-b-postgres-1 Stopped
 Container ragent-f18-b-postgres-1 Removing
 Container ragent-f18-b-postgres-1 Removed
 Container ragent-f18-b-ollama-1 Stopped
 Container ragent-f18-b-ollama-1 Removing
 Container ragent-f18-b-ollama-1 Removed
 Volume ragent-f18-b_postgres-data Removing
 Volume ragent-f18-b_ollama-data Skipped Volume was not created by Docker Compose
 Network ragent-f18-b_f18-internal Removing
 Volume ragent-f18-b_postgres-data Removed
 Network ragent-f18-b_f18-internal Removed
```

`environment-report.json` 关键字段原文：

```json
"status": "FAILED",
"testExitCode": null,
"failure": "程序“docker.exe”以非零退出代码结束: 1 (0x00000001)。",
"sourceVolumeCopied": true,
"composeStarted": true,
```

Attempt 1 没有保存 PostgreSQL 容器 `docker logs`，这里不补写缺失记录。PostgreSQL 入口
脚本 `chmod/chown` 失败及 `ragent_f18` 测试角色/pgvector 修复验证来自随后单独的诊断运行，
已在 [README](README.md) 中区分记录。
