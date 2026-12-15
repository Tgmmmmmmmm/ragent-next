# F-18 Checkpoint B — Errata

本勘误不修改 [local-embedding-report.json](local-embedding-report.json) 或
[environment-report.json](environment-report.json) 的原始内容；原始结果仍绑定运行代码
`f35d18e13d6ee2214e06989a9ecc32f96e044a6c`。

历史 B 的综合状态更正为 **`REAL_LOCAL_COMPLETED_WITH_ERRATA`**；独立 Ollama 服务端
对账保持 **`NOT_VERIFIED`**，未因工具改进而追溯转为已验证。

## 1. 采样间隔与截止延迟

历史环境报告中的 `resourceSampling.intervalsSeconds = 2` 是 **sleepSeconds 休眠参数**，
不是实际采样周期。由原始 36 个样本时间戳重算，35 个实际间隔为：

- 最小 `6.006 s`
- 中位 `6.469 s`
- 最大 `7.531 s`

原因是每次采样还要串行执行宿主 CIM 查询、`docker stats` 与容器 inspect，随后才休眠 2 秒。
因此历史最小值/最大值是按上述周期观察到的样本极值，不是连续监控极值。

容器 `mem_limit`/`memswap_limit` 是 Docker 内核持续执行的硬限制；采样阈值规则只能在一次
采样完成后作出停止决定，停止延迟至少包含实际采样周期和查询开销。历史 runner 的 pagefile
规则是“3 个连续样本”，不是单调时钟持续时间；不能把它解释为固定秒数的持续超限。后继
runner 分开记录 `sleepSeconds`、单调时钟实际采样周期与 pagefile 超限持续时间，并以
15 秒单调持续时间作为 pagefile 持续超限规则；同时记录上一采样单调时间，间隔超过
12 秒或采样失败以 `MONITORING_GAP_EXCEEDED` 停止，不累计未观测时间，最终样本进入
同一状态机。该规则未回溯应用于历史运行。

## 2. 调用对账口径

历史 `callAccounting` 的“EXACT”表示：

- 进程内代理边界计数为 34 次 `/api/embed` 尝试，34 次转发，0 次拒绝；
- 应用侧 24 个查询向量各物理嵌入一次并复用 24 次；
- 34 次业务交换在本次运行中成功完成。

它不等于独立 Ollama 服务端日志已完成对账。历史运行未在容器销毁前保存 Ollama 服务端
日志，因此独立服务端计数应标为 **`NOT_VERIFIED`**，不能由代理计数倒推为已核对。

历史应用 `/api/tags` 计数为 1 次，来自应用代理边界；Docker 健康检查流量与它分开，
未计入应用预算，但历史原始报告没有保存服务端 `/api/tags` 分流计数。历史实际模型身份
由生产客户端启动时验证 `/api/tags` 得出；历史报告未独立持久化服务端返回的模型名/
digest 字符串，因此独立服务端身份记录为 **`NOT_RECORDED`**。

后继 runner 已补充：清理前保存带时间戳的 Ollama 日志与 `ollama list`，从代理观察到的
`/api/tags` 响应记录实际模型名与 digest，并执行应用/代理/服务端三方对账；loopback
健康检查 `/api/tags` 单独统计并从应用预算中排除。该机制仅由 Fake 与合成日志验证，
**没有重跑真实模型，也不声称历史运行已具备这些证据**。

## 3. 测试镜像清理措辞

此前交接将“运行结束清理”概括为包含本地测试镜像，表述不准确：原始 runner 只自动清理
本次容器、网络和卷；`environment-report.json` 只记录构建镜像 ID。证据生成后的手工
镜像删除没有版本化记录，因此其状态标为 **`NOT_RECORDED`**，不能由本仓库证据倒推为
已完成清理。后继交接应把 runner 自动清理与证据生成后的手工动作分开记录。

后继 runner 将 `compose ps`/日志/模型清单采集分别捕获异常，无论采集是否失败都独立尝试
`compose down` 与预建卷删除；internal、无宿主端口/GPU/Live secret 同时作为启动准入门禁
和运行中失败条件。
