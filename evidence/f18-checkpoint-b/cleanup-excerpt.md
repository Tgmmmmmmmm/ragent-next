# 成功运行清理日志摘录

来源：未版本化的本地 `cleanup.log`（ignored），以下为原文必要摘录，未改写：

```text
 Volume ragent-f18-b_ollama-data Skipped Volume was not created by Docker Compose
 Volume ragent-f18-b_postgres-data Removing
 Network ragent-f18-b_f18-internal Removing
 Volume ragent-f18-b_postgres-data Removed
 Network ragent-f18-b_f18-internal Removed
ragent-f18-b_ollama-data
```

最后一行是 runner 随后显式删除预建模型副本卷的 `docker volume rm` 输出。原始自动清理
没有删除测试镜像；见 [ERRATA](ERRATA.md) 第 3 节。
