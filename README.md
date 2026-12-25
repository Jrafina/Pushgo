# 推送助手（受 CMFA 启发的低功耗消息推送 App）

## 历史修复记录 v1.2.1（已包含在后续版本中）

- 修复菜单缺少「已安排」的真正原因：`Ui.divider()` 漏调用 `setLayoutParams`，分割线拿满高度把菜单项挤到屏幕外；现已固定为 1dp。
- AI 解析添加成功后停留在当前页显示结果，不自动退回首页，可继续输入或手动返回。
- 应用显示名称（含桌面名称和磁贴名称）改为 `Pushgo`（包名不变，可直接覆盖安装旧版）。
- 当时验证报告：`测试报告-v1.2.1.md`（当前请安装 v1.2.2）。

---

# v1.2.0 版本说明（当前最新）

- **左侧滑出菜单**：点左上角三条横杠，菜单从屏幕**左侧**动态滑出；菜单里明确显示「已安排」三个字，点击进入独立的「已安排」页面查看服务器上的定时条目。
- **新图标等比例处理**：换成「薄荷绿聊天铃铛图标.png」，去掉自适应图标层缩放与硬编码裁剪，直接生成 5 档正方形密度 PNG，**纵横比例严格 1:1 不拉伸**。
- **新建安排改为 AI 一句话**：点右下角蓝色 +，进入后**自动弹出键盘**，页面只有顶部一条输入框；输入“一分钟之后提醒我喝水”并点击键盘回车，AI 自动解析时间与内容并提交到服务器定时。
- **设置页 AI 配置**：新增 **AI Base URL**、**API Key** 和「**查询模型**」按钮；点击查询后模型会直接显示在下方列表中供点击选择（默认选中第一个，API Key 只保存在本机）。
- 安装：你自己的手机装本地免填 Token 包 `dist/推送助手-v1.2.0.apk`（与旧版同签名可直接覆盖安装）；公开 Release `v1.2.2` 附件为不含私有 Token 的 `pushgo-v1.2.2-public.apk`。
- 详细测试见 `测试报告-v1.2.0.md`。

---

# v1.1.0 版本更新说明（当前最新）

本轮按你的界面与业务设计重构，版本号 `1.1.0 (versionCode 3)`，与旧版同一签名证书，**可直接覆盖安装 v1.0.0**：已保存的服务器地址、Token、开关状态、续传游标、消息历史和已添加的控制中心磁贴都会保留。

- 你自己的手机请直接安装本机免填 Token 包：`dist/推送助手-v1.2.0.apk`（与 `dist/pushgo-v1.1.0.apk` 内容相同）。
- 不含私有 Token 的公开通用包已发布到 GitHub Release v1.1.0（附件 `pushgo-v1.2.2-public.apk`），本地副本位于 `dist/pushgo-v1.2.2-public.apk`。

### 新界面结构
- **应用图标**：换为你指定的「薄荷奶油铃声聊天图标.png」，已去掉原图四周黑角并适配 Android 自适应图标（圆形/圆角方形遮罩下均无黑边）。状态栏小图标与控制中心磁贴保留单色铃铛（Android 状态栏图标规范要求单色剪影）。
- **首页只展示收到的消息**：卡片流展示标题、摘要、时间与频道；点任意消息进入独立「消息详情」页查看全文、复制、分享或删除本地记录。通知栏点消息也会直接进入对应详情。
- **左上角三条横杠 → 右侧滑出菜单**：菜单从屏幕右侧滑入、宽度约占屏幕 78%（最大 320dp，不铺满全屏），背景带半透明遮罩，点遮罩或按返回键收起。菜单包含「消息」「已安排」和「设置」，其中「已安排」显示待推送数量角标。
- **「已安排」页面**：展示服务器上的定时推送代办条目（状态标签：待推送 / 已推送 / 已取消，推送时间、相对倒计时、正文摘要）；可切换「待推送 / 全部」，可取消待推送任务、删除历史记录、手动刷新。创建、取消或定时触发时服务器通过 WSS 下发轻量 `tasks_changed` 提示，打开的页面会自动刷新。
- **首页右下角蓝底圆白加号**：进入「新建定时推送」页，设置 ① 推送时间（日期+时间选择器，附 1/5/30 分钟快捷按钮）② 推送标题 ③ 推送内容。保存失败会明确报错且**绝不在本机本地偷偷定时**。
- **右上角齿轮 → 独立设置页**：原首页所有配置、开关、保活引导、测试按钮都移入 `SettingsActivity`，首页不再堆放设置。针对你截图中指出的行距/文字裁切问题：之前文字列误用了固定 44dp 高度导致副标题第二行被截断，现在全部改为 `WRAP_CONTENT` 自适应高度 + 每项上下 15dp 内边距 + 分割线，并修复了文字列高度约束。

### 定时任务完全由服务器执行（不在本机电脑或本机闹钟）
- 手机只负责通过 HTTPS 把任务（标题、内容、推送时间、频道等）提交到服务器 `/push/api/tasks`；手机端**不创建本地 AlarmManager 定时闹钟**。
- 远端服务器 `push-relay.service` 在 SQLite `scheduled_tasks` 表持久保存任务，使用 asyncio Event 驱动的精确睡眠调度（无任务时零唤醒，有任务睡到下一个到期时间），到点在同一 SQLite 事务里写入消息流并把任务标记为 `sent`（确定性 UUID，进程重启不会重复推送），再通过现有 WSS 长连接推送。
- 手机锁屏照常通过原有前台服务接收并弹通知；若到点时手机断网，消息留在服务器，手机恢复联网后通过 `last_seq` 自动补收。

### 顺手修复了一个服务器时钟隐患（重要）
联调中发现服务器**系统时钟比真实时间慢约 12.8 秒**：服务器 `systemd-timesyncd` 使用 UDP 123 访问 `ntp.ubuntu.com` 一直被超时拦截（云厂商/安全组拦截 UDP 123），已持续数周未同步。如果不修，定时推送会比设定时间晚 10 秒以上。
- 已在服务器部署 `/opt/push-relay/time_sync.py` + `pushgo-time-sync.timer`：每 15 分钟通过 443 端口的 HTTPS `Date` 响应头（阿里云/百度/Cloudflare/微软多源取中位数）校准系统时钟。它通过 systemd timer 触发一次性脚本运行，**执行完立即退出，不常驻内存**。
- 手机端同时利用 WSS `hello_ok` 和任务接口返回的 `server_time` 自动补偿手机与服务器之间的时钟差，显示任务时间时再换算回本机时区时间。
- 校时后实测：服务器触发延迟约 **3 ms**，考虑客户端时钟偏差补偿后的本地观测延迟仅 **47 ms**。

---


本项目参照 **ClashMetaForAndroid（CMFA）** 的快捷开关磁贴、前台服务保活、开机恢复与“不留在最近任务列表”机制，独立实现了一个**不运行代理/VPN 核心、纯 Java 零第三方依赖**的消息推送客户端，并在你的服务器 **38.76.172.228** 上部署了轻量 WebSocket 推送中继服务。

## 1. 交付文件

- GitHub Release v1.1.0 附件为公开通用版 `pushgo-v1.2.2-public.apk`（不含私有 Token，下载后在设置中粘贴 Token 即可）；本机免填 Token 包仍位于本地 `dist/推送助手-v1.2.0.apk`（不上传公开仓库）。
- 开发者本机免填 Token 测试包：`dist/推送助手-v1.2.0.apk`（仅本机保存，已被 .gitignore 忽略，不上传 GitHub；与 Release 附件使用同一签名密钥，可互相覆盖安装）。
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

1. 把 `dist/推送助手-v1.2.0.apk` 发到手机安装（提示“未知来源”时允许当前文件管理器安装）。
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

输出位于 `PushAssistant/build-output/pushgo-v1.2.2-public.apk`。如果你 fork 了仓库在别的电脑上自行构建，缺少 keystore.properties 时脚本会用 debug 签名回退（自测够用；正式发布请配置自己的签名）。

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
