# PushAssistant Android 客户端

完整说明、服务器接口与荣耀机型设置步骤见上级目录的 [README.md](../README.md)。

- 纯 Java + 系统 API（minSdk 26 / targetSdk 34），无第三方依赖。
- `PushTileService`：CMFA 风格的控制中心磁贴直启/停止服务。
- `PushService`：`specialUse` 前台服务 + `START_STICKY` + 默认网络回调 + 可续租超时 WakeLock + 断线退避与兜底闹钟。
- `net/WsClient`：自实现 RFC 6455 TLS WebSocket 客户端（支持分片、ping/pong、close、SNI 与主机名校验）。
- 构建脚本：`scripts/build-apk.ps1`；公网 WSS 联调测试：`scripts/run-live-test.ps1`。
