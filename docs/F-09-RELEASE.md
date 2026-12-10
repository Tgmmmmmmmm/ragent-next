# F-09 / v0.1.0 发布记录

状态：`DONE / RELEASED / NOT_DEPLOYED`

本文记录 v0.1.0 发布事实及验收入口，不替代产品、架构、Chat 合同或 Release 附件。
实际账单金额为 `UNCONFIRMED`，不作为零费用或供应商账单保证。

## 发布身份

- GitHub Release：
  [RAGENT Next v0.1.0 — Minimal Chat](https://github.com/Tgmmmmmmmm/ragent-next/releases/tag/v0.1.0)
- Tag：`v0.1.0`
- Tag object：`4bdd2f3eba52e70fc66370e02ad9fd253d72e35f`
- Commit：`06e00c2e7e1a95000f4495728e48ec1794f240a0`
- Tree：`d24f2bcb3057bdf4e2466324d59da6d9cec9d50c`
- Main CI：[48341679283](https://github.com/Tgmmmmmmmm/ragent-next/actions/runs/48341679283)
- App image ID：`sha256:fdef822e5b505331a17536d6c75caa91682c0e90e1afda2e6c75b1e81bd860ad`
- Nginx image ID：`sha256:f5116ed4606f3eb015dd4a8e28cb9b351476dc0ad4bc6e9f93b19cec130cdf03`

## 发布附件

- `ragent-next-0.1.0.zip`
  - size：`167443005`
  - SHA-256：`06de88f0e951824f8c3b1318b89959a3a8a6c684c3e54c66e8ec17d9cc3383d0`
- `V0.1.0-RELEASE-ASSETS.sha256`
  - size：`89`
  - SHA-256：`ef9c76e24f7cab2a3d8167c4b93899834c412dcf3a35b9cd7cce151ceb5edf66`

远端发布后已重新下载附件并核对名称、大小和 SHA-256；Release 为非 Draft、非
Pre-release。

## 验收结论

- FIRST-01–07：PASS。
- LOCAL-01–12：PASS。
- MIN-01–10：PASS。
- MIN-11：PASS。维护者确认 DeepSeek 平台存在 F09-LIVE-004 的全部三次 App-path
  调用；受控 Live 覆盖真实首段、多轮、输出中 Stop、无迟到 chunk 和取消后容量回收。
- MIN-12：PASS。精确 Main/Tag/Tree、同一已验镜像、SOURCE、逐文件哈希、正式附件
  上传和远端 SHA-256 核对完成。

F09-LIVE-002 的账户归属不足证据保留为历史；其验收作用由 F09-LIVE-003-B 与
F09-LIVE-004 替代。

## 运行边界

- 默认模式：Fake。
- Live：显式配置、单独授权、临时 secret、15 分钟以内 grant、最多 4 次模型 POST、
  0.10 USD 本地预算；仅接受固定合成 fixture。
- App 仅位于 internal 网络，经专用 Nginx TLS 透传 gateway 访问
  `api.deepseek.com:443`。
- 无认证、多用户隔离、持久化或生产部署。
- 不承诺供应商账单、SLA、公网服务或跨重启预算。

## 后续

v0.1.0 不部署。v0.2.0 的范围与设计必须另行批准；本记录不授权提前实施认证、持久化、
恢复或下一轮研发。
