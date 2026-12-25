# 推送助手（受 CMFA 启发的低功耗消息推送 App）

本项目参照 **ClashMetaForAndroid（CMFA）** 的快捷开关磁贴、前台服务保活、开机恢复与“不留在最近任务列表”机制，独立实现了一个**不运行代理/VPN 核心、纯 Java 零第三方依赖**的消息推送客户端，并在你的服务器 **38.76.172.228** 上部署了轻量 WebSocket 推送中继服务。

## 1. 交付文件

- GitHub Release 公开附件：`pushgo-v1.0.0.apk`（**通用版，不含私有服务器 Token**，公开仓库可安全分发；首次打开后填入自己的 WSS 地址与 Token 即可）。
- 开发者本机免填 Token 测试包：`dist/推送助手-v1.0.0.apk`（仅本机保存，已被 .gitignore 忽略，不上传 GitHub；与 Release 附件使用同一签名密钥，可互相覆盖安装）。
- 详细验证结果见 [测试报告.md](测试报告.md)
- Android 源码：`PushAssistant/`
- 服务端源码与部署脚本：`push-server/`（远端部署在 `/opt/push-relay/server.py`）
- 服务器连接配置与本机密钥配置：`.secrets/push-server.json`（**请勿外发**）
- 签名密钥：`PushAssistant/keystore/push-release.jks` 与 `PushAssistant/keystore.properties`（**升级时必须用同一套，务必备份**）

> APK 默认已经内置了你这台服务器的 WSS 地址、Token 和 `default` 频道，安装后即可连接。这是为了方便测试；**不要把内置 Token 的 APK 公开发布**，拿到 APK 的人可以提取 Token 向你的频道推送消息。`android:allowBackup="false"` 和 `dataExtractionRules` 已禁止把 Token/历史备份到云端。

---

## 2. 四项需求的实现方式

### 需求 1：装上 App 能收到消息并发出提醒

- 手机与服务器建立一条持久的 **WSS（WebSocket over TLS，443 端口）** 长连接：
  - 地址：`wss://38-76-172-228.sslip.io/push/ws`
  - 证书：服务器 Caddy 已为该域名配置有效 Let's Encrypt 证书；客户端额外开启证书链 + 主机名校验（`HTTPS` endpoint identification）与显式 SNI。
  - 鉴权：HTTP Upgrade 请求头携带 `Authorization: Bearer <token>`，服务端鉴权失败直接返回 HTTP 401，不进入 WebSocket。
- 收到 `message` 帧后：
  1. 先写入本机 `AtomicFile` 原子保存的有界历史（最多 200 条），按 `seq`/`id` 去重；
  2. 更新续传游标 `last_seq`；
  3. 发送 Android 通知（默认高优先级、铃声 + 振动、横幅，支持锁屏显示或隐藏内容）；
  4. App 界面历史卡片同步刷新（即使通知权限被拒，消息也已保存在历史里）。
- 断网/锁屏期间发出的消息会存入服务端 SQLite（默认保留 7 天，最多最新 5000 条）。重连时 App 发送 `last_seq`，服务端按序补发错过的消息，不会永久丢失，也不会重复弹通知。

### 需求 2：像 CMFA 一样右下角开启/关闭，且上滑任务列表看不到 App

你提供的两张控制中心截图右下角是 **Android 快捷开关磁贴（`TileService`）**，而不是普通悬浮窗。我们按 CMFA 的方式实现：

- `PushTileService` 声明 `android.service.quicksettings.action.QS_TILE` 和 `BIND_QUICK_SETTINGS_TILE`。
- 点击磁贴：直接 `startForegroundService` 或发送停止指令，**不启动 Activity**，所以没有界面被打开。
- 再次点击磁贴：停止推送服务，磁贴变灰（副标题“已关闭”），断开后停止 WakeLock 并释放所有 socket/回调。
- 打开控制中心面板时 `onStartListening()` 查询真实运行状态并监听本应用内部广播刷新，面板收起后注销接收器，不常驻监听。
- 长按磁贴打开本 App 设置页（通过 `android.service.quicksettings.action.QS_TILE_PREFERENCES`）。
- **任务列表不可见**由三层保证：
  1. Manifest 的 `MainActivity` 与 `WakeAlertActivity` 均设置 `android:excludeFromRecents="true"`；
  2. `MainActivity.onCreate/onResume` 像 CMFA `BaseActivity` 一样遍历 `ActivityManager.getAppTasks()` 调用 `setExcludeFromRecents(true)`；
  3. 磁贴点击根本不创建 Activity；`PushService` 设置 `android:stopWithTask="false"`，后台服务不依附于任务卡片。
- 补充：Android 系统规定常驻前台服务必须有一条持续通知。本 App 的状态通知设为 `IMPORTANCE_LOW`（无声音、不震动、不显示角标）且 `VISIBILITY_SECRET`（**锁屏界面隐藏**），下拉通知栏可看到一行低调的“推送助手”，但上滑最近任务列表不会出现本 App。

### 需求 3：锁屏后依旧能收到消息

四层配合：

1. `specialUse` 类型前台服务（与 CMFA 相同，避开 Android 15 对 `dataSync` 类型前台服务的 6 小时超时限制，也避开 `BOOT_COMPLETED` 启动部分受限类型 FGS 的限制），返回 `START_STICKY`。
2. **可选 WakeLock（默认开启）**：持有带 10 分钟超时的 `PARTIAL_WAKE_LOCK` 并每 4 分钟续租一次。线程平时阻塞在 socket `read` 上不空转；若进程被系统强杀且未走到 `onDestroy`，锁最多 10 分钟自动过期，不会无限漏电。
3. 网络切换感知：用 `ConnectivityManager.registerDefaultNetworkCallback`（不添加 `NET_CAPABILITY_FOREGROUND`，避免后台收不到回调）在默认网络切换或断网时立即重连。断开后指数退避（2s/5s/10s/20s/40s/60s/120s + 抖动）；401 鉴权错误退避 5 分钟避免无效耗电。仅在未连接时调度 `AlarmManager.setAndAllowWhileIdle` 兜底唤醒，一旦连接成功立即取消闹钟。
4. **手机系统设置（国产 ROM 决定性因素）**：App 内提供按钮引导开启：
   - 通知权限、锁屏通知显示；
   - 电池优化白名单（`ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`）；
   - 厂商「应用启动管理」中改为手动管理并勾选自启动、后台活动。

> 必须了解的系统边界：如果用户在系统设置里点「强行停止」，或某些清理软件执行强制停止，Android 会阻止一切广播/服务自启直到用户下次手动打开 App 或再次点击磁贴。CMFA 同样受这个系统规则约束。

### 需求 4：长时间开启尽量低资源消耗

| 方面 | 本实现 | 对比/说明 |
|---|---|---|
| APK 体积 | **43,012 字节（约 43 KB）**（R8 压缩后，纯 Java + 系统 API） | CMFA 包含原生内核与 Geo 数据通常为几十 MB |
| 第三方运行库 | **0 个**（不用 AndroidX/Kotlin/OkHttp/Gson） | 少 dex、少类加载、低常驻堆内存 |
| 后台线程 | 1 个 `HandlerThread` + 连接时 1 个阻塞读 socket 线程 | 断开后读线程退出；无忙碌轮询 |
| 流量消耗 | 默认每 180 秒一个 8 字节 Ping/Pong（加 TLS 头约几十字节） | 不在 App 内定时 HTTP 轮询；心跳不触发 UI/磁贴刷新 |
| 服务端资源 | 实测进程 RSS 约 **13 MB**、单线程 asyncio | systemd 限制 `MemoryMax=128M`、只监听 `127.0.0.1:18765` |
| 服务端磁盘 | SQLite WAL；仅收到新推送时写库 | Ping/Pong/ack 均不写磁盘；每小时清理过期数据并裁剪至 5000 条 |

省电调节建议：
- 移动网络心跳建议 180 秒；Wi-Fi 为主的网络可调到 240–300 秒（App 内范围 60–900 秒）。
- 若所在机型锁屏依然秒收，可关闭「锁屏深度保活（WakeLock）」进一步省电；若关闭后深睡延迟，再打开即可。

---

## 3. 与 CMFA 源码的对照位置

| 功能 | 参考的 CMFA 文件 | 本项目的实现 |
|---|---|---|
| 右下角磁贴开关与广播刷新 | `ClashMetaForAndroid-main/app/src/main/java/com/github/kr328/clash/TileService.kt`（21–105 行） | `PushTileService.java` |
| 前台服务兼容启动与 `specialUse` 类型 | `common/.../compat/Services.kt`；`service/src/main/AndroidManifest.xml` | `Compat.java`、`AndroidManifest.xml` |
| 服务启动先发状态通知、`START_STICKY`、销毁广播 | `service/.../ClashService.kt`（69–103 行） | `PushService.java` |
| 低干扰常驻通知 | `service/.../StaticNotificationModule.kt` | `NotificationHelper.java`（额外加 `VISIBILITY_SECRET` 隐藏锁屏状态条） |
| 网络变化监听 | `service/.../NetworkObserveModule.kt` | `registerDefaultNetworkCallback`（更适合后台网络切换重连） |
| 开机与更新后恢复 | `app/.../RestartReceiver.kt` 及 Manifest 广播声明 | `BootReceiver.java`（受“开机自启恢复”开关与 `enabled` 状态约束） |
| 不在最近任务显示 | `BaseActivity.kt` 93–96 行、`AndroidManifest.xml` 76 行 | Manifest `excludeFromRecents` + `appTasks` 遍历设置 + 磁贴不启动 Activity |

与 CMFA 最大的不同：**没有使用 `VpnService`、代理核心、GeoIP 或原生 NDK 库**，因为消息推送只需要一条轻量 WSS 长连接。

---

## 4. 荣耀手机（与你截图机型一致）首次使用步骤

1. 把 `dist/推送助手-v1.0.0.apk` 发到手机安装（提示“未知来源”时允许当前文件管理器安装）。
2. 打开「推送助手」，允许**通知权限**。
3. 点「电池优化白名单」→ 允许。
4. 点「磁贴/自启说明」→「去应用启动管理」（或手动进 设置 → 应用 → 应用启动管理）：
   - 找到「推送助手」，关闭「自动管理」，手动勾选 **自启动、后台活动**（荣耀部分版本叫关联启动/后台活动）。
5. 系统 设置 → 通知和状态栏 → 锁屏通知：设为显示通知；确保推送助手允许锁屏通知。
6. 添加磁贴：
   - 点 App 里的「请求添加控制中心磁贴」（Android 13+/支持的 ROM 会弹系统确认框），或者手动：下拉两次控制中心 → 右上角铅笔/编辑 → 找到铃铛图标的「推送助手」拖到常用区域。
   - 你截图右下角原本是 Clash Meta 的位置，可以直接把「推送助手」放在它旁边或替换它。
7. 点一下磁贴让它变蓝（副标题“已连接”），上滑进入最近任务：应显示“最近无运行应用”或没有推送助手卡片。
8. 锁屏，用电脑执行下面的发送命令测试；也可以直接在 App 里点「云端端到端测试」。

如果点「云端端到端测试」后手机立刻收到通知：说明 **服务器 → WSS → 后台服务 → 历史保存 → 系统通知** 全链路通了。之后锁屏测试 30 分钟、1 小时、跨夜间，验证长时间休眠与网络切换。

---

## 5. 服务端接口与测试推送方法

服务端已部署在你的服务器：

- 进程：systemd 服务 `push-relay.service`（开机自启，独立低权限用户 `pushrelay` 运行，加固参数含 `NoNewPrivileges`、`ProtectSystem=strict`、`MemoryMax=128M`）
- 本地监听：`127.0.0.1:18765`（不对公网直接开放端口，UFW 不需要新开口子）
- 入口：Caddy 在现有站点 `38-76-172-228.sslip.io` 内新增 `handle_path /push/*` 反向代理（其余 `openlist.memoxx.eu.cc`、`/fclip/*`、Docker 服务均未改动；Caddyfile 有 `.bak.push-*` 备份）

接口（公网基址 `https://38-76-172-228.sslip.io/push`）：

- `GET /health`：无需鉴权健康检查。
- `GET /api/status`：Bearer 鉴权，返回在线连接数、设备 ID、最大 seq、库存消息数、运行时长。
- `POST /api/send`：Bearer 鉴权，JSON 字段：
  - `title`（可选，默认“消息提醒”）
  - `body`（必填字符串，最长 8000 字符）
  - `channel`（可选，默认 `default`；消息频道为 `"*"` 时广播到所有频道，App 只订阅自己配置的频道）
  - `ttl`（可选秒数，默认 604800=7 天，范围 60–2592000）
  - `priority`（`"high"` 默认 / `"normal"`）

### 从电脑发送一条测试消息（推荐，UTF-8 不会乱码）

在项目根目录运行：

```powershell
python .\push-server\send-test.py "服务器标题" "这是来自电脑的测试正文"
```

或 PowerShell 原生方式（注意 PS 5.1 中文 body 要转 UTF-8 字节数组）：

```powershell
$cred = Get-Content .\.secrets\push-server.json -Raw | ConvertFrom-Json
$body = [System.Text.Encoding]::UTF8.GetBytes('{"title":"测试标题","body":"你好，手机"}')
Invoke-RestMethod -Method Post -Uri $cred.api_url -Headers @{ Authorization = "Bearer $($cred.token)" } -ContentType "application/json; charset=utf-8" -Body $body
```

### 查询在线状态

```powershell
$cred = Get-Content .\.secrets\push-server.json -Raw | ConvertFrom-Json
Invoke-RestMethod -Uri $cred.status_url -Headers @{ Authorization = "Bearer $($cred.token)" }
```

查看服务器运行日志：

```bash
ssh -p 22 root@38.76.172.228 "journalctl -u push-relay -n 50 --no-pager"
```

> 说明：你提供的 SSH 端口 **15130** 实测连接超时，而 **22** 端口可以用你电脑现有的 `~/.ssh/id_ed25519` 正常登录（服务器 UFW 也只放行 22/80/443），因此服务端通过 **SSH 22** 部署，业务流量走 **HTTPS/WSS 443**，无需开放 15130。

---

## 6. 重新构建、签名与 ADB 安装

源码要求 JDK 17、Android SDK 34、Gradle 8.7 + AGP 8.5.2（你电脑上已有缓存）。因为当前文件夹路径含中文，构建脚本会自动把源码复制到 `%LOCALAPPDATA%\Temp\push-assistant-work`（纯 ASCII 路径）离线构建并复制回 APK。

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\PushAssistant\scripts\build-apk.ps1
```

构建会从项目同级目录的 `.secrets/push-server.json`（可参照 `push-server/config.example.json` 创建）读取 `wss_url` 和 `token` 写入 `BuildConfig` 默认值；**该文件被 .gitignore 忽略，源码仓库里不硬编码 token**。

若要构建**不含本机私有 Token、可公开发布**的通用 APK（与 GitHub Release 附件一致）：

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\PushAssistant\scripts\build-apk.ps1 -NoEmbeddedToken
```

输出位于 `PushAssistant/build-output/pushgo-1.0.0-public.apk`。如果你 fork 了仓库在别的电脑上自行构建，缺少 keystore.properties 时脚本会用 debug 签名回退（自测够用；正式发布请配置自己的签名）。

如果手机通过 USB 连接电脑并开启了 USB 调试：

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\PushAssistant\scripts\install-via-adb.ps1
```

（加 `-GrantRuntimePermissions` 可通过 `adb install -g` 顺带授予通知权限。）

**密钥保管**：以后修改代码升级时，`versionCode` 递增并用原来的 `PushAssistant/keystore/push-release.jks` 和 `keystore.properties` 签名，手机才能覆盖安装（否则系统会提示签名冲突，只能卸载重装）。

---

## 7. 后期以“邮件”为消息源的建议方案（不用改手机端连接架构）

你提到后期打算以邮件作为手机接收消息的源，推荐两种路线，优先第一种：

### 方案 A（最省电，推荐）：服务端收邮件，再走现有推送通道

- 在手机端保持现在的**一条** WSS 长连接不变（手机不需要保存邮箱密码，也不多发连接）。
- 在服务器上增加一个 `push-mail-bridge.service`：
  - 用 IMAP over SSL（端口 993，QQ/163 用授权码，Gmail/Outlook 用 OAuth 或应用专用密码）连接邮箱；
  - 用 **IMAP IDLE** 实时监听（断线重连 + 每 20–25 分钟重新 IDLE），或每 60 秒在服务器侧轮询一次（轮询发生在服务器，不消耗手机流量和电量）；
  - 解析邮件头 `From`、`Subject` 和纯文本正文摘要，过滤广告/白名单发件人，然后 POST 到 `http://127.0.0.1:18765/api/send`（服务器内部回环地址，免公网往返），Token 与手机一致；
  - 用邮件 `Message-ID` 做去重，邮箱游标保存在服务端小状态文件里。
- 手机端零改动：收到的标题就是邮件主题，正文就是发件人 + 邮件摘要，同样支持锁屏响铃振动和离线补收。

### 方案 B：直接转发手机上已有邮箱 App 的通知

- 在 App 里增加 `NotificationListenerService`（通知使用权），监听用户指定的邮箱 App（如 QQ 邮箱、Gmail、系统邮件）发出的通知，把标题和文本直接弹到本机。
- 优点：不依赖邮件协议，和邮箱 App 显示内容一致；缺点：手机上同时运行两个常驻服务/监听，且如果手机邮件 App 本身锁屏延迟，转发也会跟着延迟。

进入第二阶段时告诉我你的邮箱类型（QQ/163/Gmail/Outlook/企业邮箱）和想要的筛选规则即可按方案 A 继续扩展。
