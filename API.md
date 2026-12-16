# rfreeze 0.4.0 本机 API

先打开 App，确认已授权 root。在**手机本机**执行下列示例，`com.example.rfreeze.probe` 仅代表已安装、可安全处置的测试包。不要对通信、输入法、桌面、远程连接或系统关键应用进行试操作。

```sh
base=http://127.0.0.1:8790
json='Content-Type: application/json'
```

- 只监听回环地址。GUI 请求带 `X-From: gui`，AI / 脚本不带该头，记录为 `api`。它是来源标记，不是鉴权；不要把服务转发到外网。
- POST 发送 UTF-8 JSON 对象，`pkg` 是包名字符串，须匹配 `^[A-Za-z0-9_.]+$`。先查列表核实目标；写请求会直接执行，不会弹出 GUI 确认框。
- 除图标和首页外均返回 JSON。**HTTP 200 不保证执行成功**：先检查 `error`；单发写必须 `ok === true`，批量逐项看 `results`。未匹配的路由返回 404，服务异常返回 500。超时后先查列表和日志，不要直接重放写请求。

### v0.4.1（versionCode 9）

- 冻结瞬间（pm hide 之前）抓取应用显示名与图标：显示名存入审计记录 JSON 的 `name` 字段，图标 PNG（96px）落 `filesDir/icon_cache/<pkg>`。hidden 包对 PackageManager 普通查询不可见（NameNotFound），列表显示名优先读审计记录回退包名；`/api/icon` 优先读文件缓存。
- 存量迁移：对已冻结包重跑一轮 unfreeze→freeze 即可回填 name/icon。

## GET /api/list — 全量应用

请求：无参数。响应：`apps` 数组，合并第三方包与主用户（用户 0）已安装的隐藏包，排除 rfreeze 自身。通常缓存 5 秒，服务内冻结、解冻立即使缓存失效。隐藏后读不到名称时 `name` 回退为包名。

```sh
curl -fsS "$base/api/list"
```

```json
{"apps":[{"pkg":"com.example.rfreeze.probe","name":"com.example.rfreeze.probe","frozen":true,"hidden":true,"frozenAt":1797402113000,"frozenBy":"api"}]}
```

| `frozen` | `hidden` | 含义 | 恢复或切换 |
|---|---|---|---|
| false | false | 未冻结 | `freeze` |
| true | true | 已冻结，图标已隐藏 | `unfreeze` |
| false | true | 已隐藏，无本服务的冻结记录 | `unfreeze` |
| true | false | 旧版仅暂停或系统禁用，不宣称已隐藏 | 旧版暂停可 `unfreeze`；系统禁用不由本服务启用 |

`frozenAt` 为本次成功冻结的 Unix 毫秒时间，`frozenBy` 为 `gui`（App 界面）或 `api`（AI 命令）。无记录或已解冻时两字段均为 JSON `null`，不要从日志推断来源。

升级不会自动改动旧版仅暂停的包。若需要隐藏这类包的图标，先单发解冻，确认恢复后再冻结。不要为迁移而批量重放旧日志。

## POST /api/freeze — 冻结并隐藏

请求：`{"pkg":"com.example.rfreeze.probe"}`，多余字段忽略。只用 `pm hide` 冻结，不再退回仅暂停。写后核对目标包的实际安装与隐藏状态；不存在或无法核实均返回失败。响应示例：`{"ok":true}` 或 `{"ok":false,"error":"pm hide failed"}`。

```sh
curl -fsS "$base/api/freeze" -H "$json" -d '{"pkg":"com.example.rfreeze.probe"}'
```

## POST /api/unfreeze — 解冻 / 恢复隐藏包

请求：`{"pkg":"com.example.rfreeze.probe"}`。执行 `pm unhide` 和 `pm unsuspend`，兼容旧版。核实主用户的 `hidden=false` 且 `suspended=false` 后移除当前冻结记录，不删除日志。响应示例：`{"ok":true}` 或 `{"ok":false,"error":"pm command failed"}`。

```sh
curl -fsS "$base/api/unfreeze" -H "$json" -d '{"pkg":"com.example.rfreeze.probe"}'
```

## POST /api/batch — 最多 50 项，按顺序执行

请求：`ops` 数组，每项含 `op`（仅 `freeze` 或 `unfreeze`）和 `pkg`。允许重复包名，空数组为空操作。**不支持 `kill`**。缺少数组、JSON 错误或超过 50 项在执行前整批拒绝，例如 `{"error":"too many ops (max 50)"}`。

```sh
curl -fsS "$base/api/batch" -H "$json" -d '{"ops":[{"op":"freeze","pkg":"com.example.rfreeze.probe"},{"op":"unfreeze","pkg":"com.example.rfreeze.probe"}]}'
```

响应按输入顺序，每项记一条日志，失败项含 `error`（如 `unsupported op`、`illegal pkg`），继续执行后续项，不回滚。`done` 是成功数，`failed` 是失败数。上例最终恢复原本未冻结的测试包：

```json
{"results":[{"pkg":"com.example.rfreeze.probe","op":"freeze","ok":true},{"pkg":"com.example.rfreeze.probe","op":"unfreeze","ok":true}],"summary":{"done":2,"failed":0}}
```

## GET /api/mem — 进程内存快照

请求：无参数。响应：`procs` 按 RSS 降序，`rss` 单位 KiB，`pid` 是进程号，`fg` 表示快照记录的前台活动标记。缓存约 5 秒。进程名不一定是包名。

```sh
curl -fsS "$base/api/mem"
```

```json
{"procs":[{"name":"com.example.app","rss":8192,"pid":1234,"fg":false}]}
```

## POST /api/kill — 仅单发强行停止

请求：`{"pkg":"com.example.rfreeze.probe"}`，不是 PID 或带冒号的子进程名。先单独确认目标及未保存数据丢失风险。`am force-stop` 作用于整个应用，系统关键进程有拒绝名单。响应：`{"ok":true}` 或 `{"error":"kill failed or denied"}`、`{"error":"illegal pkg"}`。

```sh
curl -fsS "$base/api/kill" -H "$json" -d '{"pkg":"com.example.rfreeze.probe"}'
```

## GET /api/log — 最近 50 条操作

请求：无参数。响应：`log` 从旧到新，`time` 为设备当地时间。`who` 区分 `api` / `gui`，`result` 为 `ok`、`failed`、`rejected:...` 或历史设置值。

```sh
curl -fsS "$base/api/log"
```

```json
{"log":[{"time":"2026-12-16 14:21:53","who":"api","pkg":"com.example.rfreeze.probe","action":"freeze","result":"ok"}]}
```

## GET /api/settings 和 POST /api/settings — 兼容路由

GET 无参数，响应 `{"freezeMode":"hide"}`。POST 接收旧客户端的 JSON 对象，忽略字段，不写入偏好，不改变冻结行为；响应 `{"ok":true,"freezeMode":"hide"}`，非法请求 `{"error":"bad json"}`。主题仅存于前端 `localStorage`，无服务端开关。

```sh
curl -fsS "$base/api/settings"
curl -fsS "$base/api/settings" -H "$json" -d '{}'
```

## GET /api/icon?pkg=… — 应用图标

请求：查询参数 `pkg`。响应：200 `image/png`（96×96），包名非法、包不可见或图标不可用时为 404 空响应。不要按 JSON 解析。

```sh
curl -fsS "$base/api/icon?pkg=com.example.rfreeze.probe" -o probe.png
```

## GET /api/diag — 诊断（可选）

请求：无参数。响应为 JSON，含 `su_id_code`、`su_pm_code`、`su_dump_code`、`su_dump_ms`、`hp_size` 等诊断结果及部分命令输出，可能含本机包名。耗时较长，勿轮询。

```sh
curl -fsS "$base/api/diag"
```

## GET / — 内嵌界面

请求：无参数。响应：200 `text/html; charset=utf-8`，单文件离线页面。

```sh
curl -fsS "$base/" -o rfreeze.html
```
