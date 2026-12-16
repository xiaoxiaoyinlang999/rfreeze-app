# rfreeze — App 冻结管理器

Android 应用冻结器，root 权限下用 `pm hide` / `pm suspend` 停用第三方应用——不卸载、不清数据，随时可恢复。提供 GUI 与本机 HTTP API 双操作通道：手机上点图标是可视化界面，`curl 127.0.0.1:8790` 调的是同一套接口，适合脚本与 AI 助手自动化。

## 功能

- **冻结 / 解冻**：`pm hide` 隐藏（图标与列表中消失）+ `pm suspend` 暂停双模式，解冻自动执行 `pm unhide` / `pm unsuspend`，兼容旧版包
- **写入核验**：每次冻结/解冻后通过 `dumpsys package` 核实目标包实际状态，不把「命令返回 0」当成功
- **GUI**：WebView 单页界面，应用列表 / 进程内存两个视图；分类 tab、搜索、排序、骨架屏；主题跟随系统（浅色 / 深色 / 自动）
- **审计日志**：每次操作记录时间、来源（GUI / API）、包名、结果，GUI 内可查，`/api/log` 可取
- **批量操作**：`/api/batch` 按序处理最多 50 项冻结或解冻，逐项回报结果
- **图标缓存**：冻结瞬间抓取应用名与图标，隐藏后列表仍显示真实名称
- **后台常驻**：前台服务 + 常驻通知，开机自启，服务不杀 API 就一直可用

## 系统要求

- Android 8.0+（minSdk 26），主要在 Android 16 实机验证
- root 权限（KernelSU / Magisk 均可），首次启动需在管理器中授权 `su`

## 安装

1. 下载 APK（见下方「构建」），安装前允许未知来源
2. 打开 rfreeze，在 root 管理器弹窗中点「允许」——不授权则列表为空
3. 建议开启通知权限，常驻通知表示服务存活

## 使用

- **GUI**：应用页选目标 → 冻结 → 确认框确认。已冻结 / 已隐藏的应用集中在对应分类，随时解冻。
- **API**：见 [API.md](API.md)，含全部路由、请求响应、审计字段与 curl 示例。
- ⚠️ **没有保护名单**：所有应用一视同仁可冻可解。冻结通讯、输入法、桌面、系统关键应用会让它们立即不可用——GUI 的确认框是唯一防线，脚本侧请自行核对包名。服务类应用被冻后其承载的功能会断（通讯、输入、SSH 等）。

## 构建

仓库自带 GitHub Actions，push 自动构建，APK 在 Actions artifact 中下载（保留 30 天）。

本地构建需要 JDK 17 + Android SDK + Gradle 8.9：

```sh
gradle assembleDebug
```

> 仓库刻意不带 gradle wrapper jar（二进制文件），CI 用 `gradle/actions/setup-gradle` 直接安装 Gradle。

**签名**：签名密钥不进仓库。构建时从环境变量读取：

| 变量 | 含义 |
|---|---|
| `RFREEZE_KS` | PKCS#12 keystore 文件路径 |
| `RFREEZE_KS_PASS` | keystore 与 key 的密码 |

未设置时回退默认 debug 签名。CI 中由 repo secrets `RFREEZE_KEYSTORE_B64`（keystore 文件 base64）与 `RFREEZE_KS_PASS` 注入。

## 安全设计

- HTTP 服务只监听 `127.0.0.1:8790` 回环地址，外部网络不可达，请勿转发到外网
- 包名必须匹配 `^[A-Za-z0-9_.]+$` 白名单正则才允许拼进 `su -c` 命令（防注入，无条件保留）
- `X-From: gui` 请求头仅作审计来源标记，不是鉴权
- 操作日志写入应用私有目录（JSONL），无外部存储权限
- 仓库历史不含签名密钥，keystore 由构建时 secrets 注入

## 免责

root 冻结属高风险操作，冻结不当可能导致应用无法启动、系统功能异常。本项目按「现状」提供，不附带任何担保；因冻结操作造成的后果由操作者自行承担。

## License

[MIT](LICENSE)
