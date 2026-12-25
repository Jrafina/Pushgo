# push-relay 定时推送 / 代办任务 API（scheduled_tasks）

本文档说明 push-relay 新增的定时任务 HTTP 接口、字段约束、WebSocket 控制帧与调度行为。

- 鉴权方式：所有 `/api/tasks*` 接口均要求 HTTP Header `Authorization: Bearer <TOKEN>`（使用 `hmac.compare_digest` 常量时间比对）。
- 前缀兼容：同时支持 `/api/tasks...` 与 `/push/api/tasks...`（公网经 Caddy 访问时使用 `/push/api/...` 前缀）。
- 请求体：`POST` 接口接收 `Content-Type: application/json` 的 UTF-8 JSON 对象，最大 `64 KiB`（超过返回 413）。
- 响应格式：成功返回 `{"ok":true,...}`；失败统一返回 `{"ok":false,"error":"<code>"}` 与对应 HTTP 状态码，并带 CORS 头。
- 限流：任务接口使用独立 RateLimiter（每 IP **120 次/分钟**），与 `POST /api/send` 的 60 次/分钟配额互不影响。超额返回 `429 rate_limited`。
- 任务触发后产生的推送就是普通消息（严格 8 键 WS 帧、写入 `messages` 表、支持 `last_seq` backlog 补收、遵守 TTL 与 5000 条容量裁剪）。任务控制帧**不会**写入 `messages` 表，也不占用 `seq`。

## 1. Task 对象字段（严格 12 个键）

| 字段 | 类型 | 说明 |
|---|---|---|
| `id` | string | 任务 UUID（创建时 `uuid.uuid4()`） |
| `title` | string | 标题（trim 后非空、1..200 字符；默认 `"定时提醒"`） |
| `body` | string | 正文（必填字符串，0..8000 字符） |
| `channel` | string | 目标频道（默认 `"default"`，非通配 `valid_channel`） |
| `priority` | string | `"high"` 或 `"normal"`（默认 `"high"`） |
| `ttl` | int | 消息存活秒数（60..2592000，默认 `604800`） |
| `run_at` | int | 计划触发时间（epoch **毫秒**） |
| `created_at` | int | 任务创建时间（epoch 毫秒） |
| `status` | string | `"pending"`、`"sent"`、`"cancelled"` |
| `sent_at` | int \| null | 实际触发时间（epoch 毫秒），未发送为 `null` |
| `cancelled_at` | int \| null | 取消时间（epoch 毫秒），未取消为 `null` |
| `message_seq` | int \| null | 触发后生成的 `messages.seq`，未发送为 `null` |

## 2. HTTP 接口

### 2.1 `GET /api/tasks`
- Query：
  - `status`：`pending` 或 `all`（默认 `all`）。
  - `limit`：整数，默认 `500`，最大 `500`。
- 排序：`pending` 任务在前按 `run_at` 升序；非 `pending`（`sent`/`cancelled`）在后按完成时间 `COALESCE(sent_at, cancelled_at, created_at)` 降序。
- 响应 `200`：
  ```json
  {"ok":true,"server_time":1766710000000,"tasks":[{"id":"...","title":"定时提醒","body":"...","channel":"default","priority":"high","ttl":604800,"run_at":1766710060000,"created_at":1766710000000,"status":"pending","sent_at":null,"cancelled_at":null,"message_seq":null}]}
  ```
- 错误：`400 invalid_status`、`400 invalid_limit`、`401 unauthorized`、`429 rate_limited`。

### 2.2 `POST /api/tasks`
请求 JSON：
- `body`（必填）：字符串，长度 ≤ 8000。
- `run_at`（必填）：整数 epoch 毫秒（不能是 bool），允许范围 `[now_ms()-60000, now_ms()+5年]`（允许 1 分钟内误差/立即触发）。超出范围或类型错误返回 `400 invalid_run_at`。
- `title`（可选）：默认 `"定时提醒"`，trim 后非空且 ≤ 200 字符。
- `channel`（可选）：默认 `"default"`，非通配频道名。
- `priority`（可选）：`"high"` 或 `"normal"`（默认 `"high"`）。
- `ttl`（可选）：默认 `604800`，整数范围 60..2592000 秒。

行为：写入 `scheduled_tasks(status='pending')` 并提交，立即唤醒内存调度器，向订阅 `task.channel`（或 `*`）的在线 WS 广播 `tasks_changed`。
- 成功 `200`：`{"ok":true,"task":{...}}`
- 其他错误：`429 too_many_pending_tasks`（pending 已达 5000 上限）、`400 invalid_title/invalid_body/invalid_channel/invalid_priority/invalid_ttl`。

### 2.3 `POST /api/tasks/cancel`
请求 JSON：`{"id":"<task_id>"}`
- `pending` → 原子改为 `cancelled`，写 `cancelled_at`，唤醒调度器并广播 `tasks_changed` → `200 {"ok":true,"task":{...}}`。
- 已是 `cancelled` → 幂等返回 `200 {"ok":true,"task":{...}}`（时间不变）。
- 已是 `sent` → `409 {"ok":false,"error":"task_already_sent"}`（不会改变状态）。
- 不存在 → `404 {"ok":false,"error":"task_not_found"}`。

### 2.4 `POST /api/tasks/delete`
请求 JSON：`{"id":"<task_id>"}`
- 删除 `scheduled_tasks` 中该行（**不影响**已发出的 `messages` 记录），唤醒调度器并向原频道广播 `tasks_changed`。
- 成功：`200 {"ok":true,"deleted":true}`；不存在：`404`。

## 3. WebSocket 行为

- 连接与 `hello` 协议完全不变（`hello_ok` 仍为 4 键；消息帧严格为 `type,seq,id,channel,title,body,ts,priority` 8 键）。
- 当某频道的任务被创建、取消、删除或触发时，服务器向 `conn.channel == task.channel` 或 `conn.channel == "*"` 的在线 WS 发送轻量控制帧：
  ```json
  {"type":"tasks_changed","at":1766710000123}
  ```
  App / 客户端收到 `tasks_changed` 后可按需调用 `GET /api/tasks?status=all` 刷新本地任务列表；不同频道之间不会互发该事件。
- 定时任务到期时：在同一 SQLite 事务内插入 `messages`（确定性 `id = uuid5(NAMESPACE_URL, "pushgo-scheduled-task:" + task_id)`，防崩溃重试重复）并将任务标为 `sent`，事务提交成功后再实时 fanout 消息帧与 `tasks_changed`。
- 离线触发时消息已落库，设备之后用 `last_seq` 重连即可通过 backlog 补收到这条推送；服务重启后，已到期未发的 `pending` 任务会立即补触发一次，未到期任务继续精确等待。

## 4. 调用示例

以下示例中的 `TOKEN` 均为占位符，请使用部署配置中的真实 Bearer token。

### curl
```bash
BASE="https://38-76-172-228.sslip.io/push"
TOKEN="<YOUR_PUSH_TOKEN>"
RUN_AT=$(( $(date +%s) * 1000 + 60000 ))   # 1 分钟后（epoch 毫秒）

# 创建任务
curl -sS -X POST "$BASE/api/tasks" \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json; charset=utf-8" \
  -d "{\"title\":\"喝水提醒\",\"body\":\"起来喝杯水吧\",\"channel\":\"default\",\"run_at\":$RUN_AT,\"priority\":\"normal\",\"ttl\":86400}"

# 查询 pending 任务
curl -sS "$BASE/api/tasks?status=pending" -H "Authorization: Bearer $TOKEN"

# 查询全部任务
curl -sS "$BASE/api/tasks?status=all&limit=100" -H "Authorization: Bearer $TOKEN"

# 取消任务
curl -sS -X POST "$BASE/api/tasks/cancel" \
  -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '{"id":"<TASK_UUID>"}'

# 删除任务记录
curl -sS -X POST "$BASE/api/tasks/delete" \
  -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '{"id":"<TASK_UUID>"}'
```

### Python（标准库 urllib）
```python
import json
import time
import urllib.request

BASE = "https://38-76-172-228.sslip.io/push"
TOKEN = "<YOUR_PUSH_TOKEN>"


def api(method, path, payload=None):
    data = None if payload is None else json.dumps(payload, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(
        BASE + path, data=data, method=method,
        headers={"Authorization": "Bearer " + TOKEN, "Content-Type": "application/json; charset=utf-8"},
    )
    with urllib.request.urlopen(req, timeout=15) as resp:
        return json.loads(resp.read().decode("utf-8"))


run_at_ms = int(time.time() * 1000) + 60_000
created = api("POST", "/api/tasks", {
    "title": "服务器定时提醒",
    "body": "一分钟后提醒我查看构建结果",
    "channel": "default",
    "priority": "high",
    "run_at": run_at_ms,
    "ttl": 3600,
})
task_id = created["task"]["id"]
print("created:", task_id, created["task"]["status"])

print("pending:", api("GET", "/api/tasks?status=pending")["tasks"])

# 如需取消：
# print(api("POST", "/api/tasks/cancel", {"id": task_id})["task"]["status"])
# 如需删除记录：
# print(api("POST", "/api/tasks/delete", {"id": task_id}))
```
